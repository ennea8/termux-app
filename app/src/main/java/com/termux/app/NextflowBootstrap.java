package com.termux.app;

import android.content.Context;
import android.os.SystemProperties;

import androidx.annotation.NonNull;

import com.termux.shared.errors.Error;
import com.termux.shared.file.FileUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.ExecutionCommand.Runner;
import com.termux.shared.shell.command.runner.app.AppShell;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.file.TermuxFileUtils;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.util.Date;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bridges the system-side bootstrap/watchdog flow into the Termux app domain.
 * It reads shared bootstrap requests, imports staged seed data into app-private
 * storage, and launches OpenClaw as a Termux background task.
 */
final class NextflowBootstrap {

    private static final String LOG_TAG = "NextflowBootstrap";

    private static final String SHARED_DIR_PATH = "/data/local/tmp/openclaw";
    private static final String SHARED_LOG_PATH = SHARED_DIR_PATH + "/runtime.log";
    private static final String INIT_LOG_PATH = "/data/local/tmp/lobster_init.log";
    private static final String REQUEST_FILE_PATH = SHARED_DIR_PATH + "/bootstrap.request";
    private static final String DEFAULT_STAGING_DIR_PATH = "/data/local/tmp/termux_seed_staging";
    private static final String PRIVATE_STATE_DIR_PATH = TermuxConstants.TERMUX_FILES_DIR_PATH + "/.nextflow";
    private static final String PRIVATE_MARKER_PATH = PRIVATE_STATE_DIR_PATH + "/bootstrap.properties";
    private static final String OPENCLAW_SHELL_NAME = "openclaw-gateway";
    private static final String DEFAULT_OPENCLAW_PORT = "18789";
    private static final String PROP_OPENCLAW_ENABLED = "persist.lobster.openclaw.enabled";

    private static final AtomicBoolean BOOTSTRAP_RUNNING = new AtomicBoolean(false);

    private NextflowBootstrap() {
    }

    static void schedule(@NonNull TermuxService service) {
        if (!BOOTSTRAP_RUNNING.compareAndSet(false, true)) {
            logInfo("Bootstrap already running; ignoring duplicate trigger");
            return;
        }

        new Thread(() -> {
            try {
                handle(service);
            } finally {
                BOOTSTRAP_RUNNING.set(false);
            }
        }, "NextflowBootstrap").start();
    }

    private static void handle(@NonNull TermuxService service) {
        BootstrapRequest request = BootstrapRequest.load();
        logInfo("Processing bootstrap request: action=" + request.action + ", reason=" + request.reason);

        Error error = TermuxFileUtils.isTermuxFilesDirectoryAccessible(service, true, true);
        if (error != null) {
            logError("Termux files dir is not accessible: " + error.getMessage());
            return;
        }

        if (shouldImportSeed(request)) {
            error = importStagedSeed(request);
            if (error != null) {
                logError("Failed to import staged seed: " + error.getMessage());
                return;
            }
        } else {
            logInfo("Seed import skipped; existing app-private installation looks usable");
        }

        TermuxShellEnvironment.writeEnvironmentToFile(service);
        if (!isOpenClawEnabled()) {
            stopExistingOpenClawTask(service, "disabled_by_property");
            logInfo("OpenClaw bootstrap skipped because persist.lobster.openclaw.enabled=false");
            return;
        }
        ensureOpenClawTask(service, request);
    }

    private static boolean shouldImportSeed(@NonNull BootstrapRequest request) {
        File stagingDir = new File(request.stagingDirPath);
        if (!stagingDir.isDirectory()) {
            logWarn("Staging dir is not available: " + request.stagingDirPath);
            return false;
        }

        File[] stagedChildren = stagingDir.listFiles();
        if (stagedChildren == null || stagedChildren.length == 0) {
            logWarn("Staging dir is empty: " + request.stagingDirPath);
            return false;
        }

        return !openClawBinaryExists() || !new File(PRIVATE_MARKER_PATH).isFile();
    }

    private static Error importStagedSeed(@NonNull BootstrapRequest request) {
        File stagingDir = new File(request.stagingDirPath);
        File[] stagedChildren = stagingDir.listFiles();
        if (stagedChildren == null || stagedChildren.length == 0) {
            return null;
        }

        logInfo("Importing staged seed from " + request.stagingDirPath + " into " + TermuxConstants.TERMUX_FILES_DIR_PATH);

        Error error = FileUtils.createDirectoryFile(TermuxConstants.TERMUX_FILES_DIR_PATH);
        if (error != null) return error;

        for (File child : stagedChildren) {
            String destinationPath = new File(TermuxConstants.TERMUX_FILES_DIR_PATH, child.getName()).getAbsolutePath();
            if (child.isDirectory()) {
                error = FileUtils.copyDirectoryFile("nextflow staged directory", child.getAbsolutePath(), destinationPath, false);
            } else {
                error = FileUtils.copyFile("nextflow staged file", child.getAbsolutePath(), destinationPath, false);
            }

            if (error != null) return error;
        }

        fixExecutableBits(new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH));
        fixExecutableBits(new File(TermuxConstants.TERMUX_LIBEXEC_PREFIX_DIR_PATH));
        fixSharedLibraryBits(new File(TermuxConstants.TERMUX_LIB_PREFIX_DIR_PATH));
        fixExecutableBits(new File(TermuxConstants.TERMUX_HOME_DIR_PATH + "/.npm-global/bin"));

        writePrivateMarker(request);
        logInfo("Staged seed imported successfully");
        return null;
    }

    private static void ensureOpenClawTask(@NonNull TermuxService service, @NonNull BootstrapRequest request) {
        if (!isOpenClawEnabled()) {
            logInfo("OpenClaw launch skipped because persist.lobster.openclaw.enabled=false");
            stopExistingOpenClawTask(service, "disabled_before_launch");
            return;
        }

        if (!openClawBinaryExists()) {
            logWarn("OpenClaw binary not found after bootstrap; skipping launch");
            return;
        }

        AppShell existingTask = service.getTermuxTaskForShellName(OPENCLAW_SHELL_NAME);
        boolean forceRestart = shouldForceRestart(request.reason);

        if (existingTask != null && existingTask.getExecutionCommand().isExecuting()) {
            if (!forceRestart) {
                logInfo("OpenClaw task already executing; launch skipped");
                return;
            }

            logWarn("Force-restarting existing OpenClaw task due to watchdog escalation");
            existingTask.killIfExecuting(service, false);
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        String shellPath = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "sh").getAbsolutePath();
        if (!new File(shellPath).canExecute()) {
            logError("Cannot execute shell for OpenClaw launch: " + shellPath);
            return;
        }

        ExecutionCommand command = new ExecutionCommand(
            TermuxShellManager.getNextShellId(),
            shellPath,
            new String[]{"-lc", buildOpenClawCommand()},
            null,
            TermuxConstants.TERMUX_HOME_DIR_PATH,
            Runner.APP_SHELL.getName(),
            false
        );
        command.shellName = OPENCLAW_SHELL_NAME;
        command.commandLabel = "OpenClaw Gateway";
        command.commandDescription = "Launch OpenClaw gateway in the Termux app domain";

        if (service.createTermuxTask(command) != null) {
            logInfo("OpenClaw task started in termux_app domain");
        } else {
            logError("TermuxService failed to create OpenClaw task");
        }
    }

    private static boolean isOpenClawEnabled() {
        return !"false".equals(SystemProperties.get(PROP_OPENCLAW_ENABLED, "true"));
    }

    private static void stopExistingOpenClawTask(@NonNull TermuxService service, @NonNull String reason) {
        AppShell existingTask = service.getTermuxTaskForShellName(OPENCLAW_SHELL_NAME);
        if (existingTask == null || !existingTask.getExecutionCommand().isExecuting()) {
            return;
        }

        logInfo("Stopping existing OpenClaw task due to " + reason);
        existingTask.killIfExecuting(service, false);
    }

    private static String buildOpenClawCommand() {
        return ""
            + "mkdir -p \"$HOME/tmp\" \"$HOME/.npm-global/bin\" \"$HOME/.config/openclaw\"; "
            + "export PATH=\"$HOME/.npm-global/bin:$PREFIX/bin:/system/bin:$PATH\"; "
            + "export LD_LIBRARY_PATH=\"$PREFIX/lib\"; "
            + "export TMPDIR=\"$HOME/tmp\"; "
            + "export OPENCLAW_NODE_OPTIONS_READY=1; "
            + "export OPENCLAW_NODE_EXTRA_CA_CERTS_READY=1; "
            + "export OPENCLAW_DISABLE_BONJOUR=1; "
            + "export OPENCLAW_SKIP_CANVAS_HOST=1; "
            + "export OPENCLAW_SKIP_BROWSER_CONTROL_SERVER=1; "
            + "export OPENCLAW_SKIP_GMAIL_WATCHER=1; "
            + "[ -f \"$HOME/.config/openclaw/env.sh\" ] && . \"$HOME/.config/openclaw/env.sh\"; "
            + "PORT=\"${OPENCLAW_PORT:-$(getprop persist.lobster.openclaw.port 2>/dev/null)}\"; "
            + "[ -n \"$PORT\" ] || PORT=\"" + DEFAULT_OPENCLAW_PORT + "\"; "
            + "TOKEN=\"${OPENCLAW_GATEWAY_TOKEN:-helloxiaonai}\"; "
            + "exec openclaw gateway --bind loopback --port \"$PORT\" --token \"$TOKEN\" --allow-unconfigured "
            + ">> \"" + SHARED_LOG_PATH + "\" 2>&1";
    }

    private static boolean openClawBinaryExists() {
        File npmBinary = new File(TermuxConstants.TERMUX_HOME_DIR_PATH + "/.npm-global/bin/openclaw");
        File prefixBinary = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/openclaw");
        return npmBinary.canExecute() || prefixBinary.canExecute();
    }

    private static boolean shouldForceRestart(String reason) {
        if (reason == null || !reason.startsWith("watchdog_")) {
            return false;
        }

        try {
            int failureCount = Integer.parseInt(reason.substring("watchdog_".length()));
            return failureCount >= 3;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static void writePrivateMarker(@NonNull BootstrapRequest request) {
        Error error = FileUtils.createDirectoryFile(PRIVATE_STATE_DIR_PATH);
        if (error != null) {
            logWarn("Failed to create private state dir: " + error.getMessage());
            return;
        }

        Properties properties = new Properties();
        properties.setProperty("timestamp", Long.toString(System.currentTimeMillis()));
        properties.setProperty("seed_marker", request.seedMarkerPath);
        properties.setProperty("staging_dir", request.stagingDirPath);

        try (FileOutputStream outputStream = new FileOutputStream(PRIVATE_MARKER_PATH)) {
            properties.store(outputStream, "Nextflow bootstrap state");
        } catch (IOException e) {
            logWarn("Failed to write private bootstrap marker: " + e.getMessage());
        }
    }

    private static void fixExecutableBits(File directory) {
        if (directory == null || !directory.exists()) return;
        File[] children = directory.listFiles();
        if (children == null) return;

        for (File child : children) {
            if (child.isDirectory()) {
                fixExecutableBits(child);
            } else {
                // Limit execute bits to app owner; these files are app-private.
                child.setExecutable(true, true);
            }
        }
    }

    private static void fixSharedLibraryBits(File directory) {
        if (directory == null || !directory.exists()) return;
        File[] children = directory.listFiles();
        if (children == null) return;

        for (File child : children) {
            if (child.isDirectory()) {
                fixSharedLibraryBits(child);
            } else if (child.getName().endsWith(".so")) {
                child.setExecutable(true, true);
            }
        }
    }

    private static void logInfo(String message) {
        logShared("INFO ", message);
        Logger.logInfo(LOG_TAG, message);
    }

    private static void logWarn(String message) {
        logShared("WARN ", message);
        Logger.logWarn(LOG_TAG, message);
    }

    private static void logError(String message) {
        logShared("ERROR", message);
        Logger.logError(LOG_TAG, message);
    }

    private static void logShared(String level, String message) {
        String line = new Date() + " " + level + " [nextflow_bootstrap] " + message + "\n";
        appendIfExists(INIT_LOG_PATH, line);
        appendIfExists(SHARED_LOG_PATH, line);
    }

    private static void appendIfExists(String filePath, String content) {
        File file = new File(filePath);
        if (!file.isFile()) return;

        try (FileWriter writer = new FileWriter(file, true)) {
            writer.write(content);
        } catch (IOException ignored) {
        }
    }

    private static final class BootstrapRequest {
        final String action;
        final String reason;
        final String stagingDirPath;
        final String seedMarkerPath;

        BootstrapRequest(String action, String reason, String stagingDirPath, String seedMarkerPath) {
            this.action = action;
            this.reason = reason;
            this.stagingDirPath = stagingDirPath;
            this.seedMarkerPath = seedMarkerPath;
        }

        static BootstrapRequest load() {
            Properties properties = new Properties();
            File requestFile = new File(REQUEST_FILE_PATH);

            if (requestFile.isFile()) {
                try (FileInputStream inputStream = new FileInputStream(requestFile)) {
                    properties.load(inputStream);
                } catch (IOException e) {
                    Logger.logWarn(LOG_TAG, "Failed to read bootstrap request: " + e.getMessage());
                }
            }

            return new BootstrapRequest(
                properties.getProperty("action", "bootstrap"),
                properties.getProperty("reason", "service_start"),
                properties.getProperty("staging_dir", DEFAULT_STAGING_DIR_PATH),
                properties.getProperty("seed_marker", SHARED_DIR_PATH + "/seed.staged")
            );
        }
    }
}
