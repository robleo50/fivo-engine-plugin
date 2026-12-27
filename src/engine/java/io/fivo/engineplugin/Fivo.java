/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import java.io.File;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.mirth.connect.server.controllers.ConfigurationController;
import com.mirth.connect.server.controllers.ControllerFactory;
import com.mirth.connect.server.controllers.ExtensionController;

/** Where the engine classes find the plugin's core. Made once, on first use; never throws. */
public final class Fivo {
    private Fivo() {
    }

    static final Logger LOG = LogManager.getLogger(Fivo.class);
    private static volatile FivoCore core;
    private static volatile boolean failed;

    static {
        try {
            // The engines log only errors for packages they do not know. This raises the level of
            // the plugin's own logger, and of nothing else, so its start line is written.
            org.apache.logging.log4j.core.config.Configurator.setLevel(Fivo.class.getName(), org.apache.logging.log4j.Level.INFO);
        } catch (Throwable t) {
            // the status on the API says the same
        }
    }

    private static final class Facts implements FivoCore.Engine {
        @Override
        public String serverId() {
            return ControllerFactory.getFactory().createConfigurationController().getServerId();
        }

        @Override
        public String version() {
            return ControllerFactory.getFactory().createConfigurationController().getServerVersion();
        }

        @Override
        public boolean holdsChannelController() {
            return ControllerFactory.getFactory().createChannelController() instanceof FivoChannelController;
        }

        @Override
        public boolean holdsEngineController() {
            return ControllerFactory.getFactory().createEngineController() instanceof FivoEngineControllerBase;
        }

        @Override
        public boolean channelExists(String channelId) {
            return ControllerFactory.getFactory().createChannelController().getChannelById(channelId) != null;
        }
    }

    /** The core, or null while the engine is not far enough to make it. */
    public static FivoCore core() {
        FivoCore c = core;
        if (c != null || failed) {
            return c;
        }
        synchronized (Fivo.class) {
            if (core == null && !failed) {
                try {
                    ConfigurationController conf = ControllerFactory.getFactory().createConfigurationController();
                    File appData = new File(conf.getApplicationDataDir());
                    File extension = new File(ExtensionController.getExtensionsPath(), "fivo");
                    FivoCore made = new FivoCore(appData, extension, new Facts(), System::currentTimeMillis);
                    made.start();
                    core = made;
                    LOG.info("Fivo plugin " + FivoCore.VERSION + " started. Watch only: nothing is refused.");
                } catch (Throwable t) {
                    failed = true;
                    LOG.error("Fivo plugin did not start: " + Text.errorName(t));
                }
            }
            return core;
        }
    }

    /** A hook failed. Leaves a record when it can; never throws. */
    public static void error(String hook, Throwable t) {
        try {
            FivoCore c = core();
            if (c != null) {
                c.hookError(hook, t);
            }
        } catch (Throwable ignored) {
            // nothing may leave a hook
        }
    }
}
