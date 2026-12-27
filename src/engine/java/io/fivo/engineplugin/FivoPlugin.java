/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import java.util.Properties;

import com.mirth.connect.model.ExtensionPermission;
import com.mirth.connect.plugins.ServicePlugin;
import com.mirth.connect.server.controllers.ControllerFactory;

/** Starts the plugin with the engine and listens to the engine's events. */
public class FivoPlugin implements ServicePlugin {
    private FivoEventListener listener;

    @Override
    public String getPluginPointName() {
        return FivoServletInterface.PLUGIN_POINT;
    }

    @Override
    public void start() {
        try {
            FivoCore core = Fivo.core();
            if (core == null) {
                return;
            }
            listener = new FivoEventListener();
            ControllerFactory.getFactory().createEventController().addListener(listener);
            Fivo.LOG.info("Fivo plugin: guard " + core.guardState() + ", lineage " + core.lineageState() + ".");
        } catch (Throwable t) {
            Fivo.error("start", t);
        }
    }

    @Override
    public void stop() {
        try {
            if (listener != null) {
                ControllerFactory.getFactory().createEventController().removeListener(listener);
            }
            FivoCore core = Fivo.core();
            if (core != null) {
                core.stop();
            }
        } catch (Throwable t) {
            // the engine is stopping
        }
    }

    @Override
    public void init(Properties properties) {
    }

    @Override
    public void update(Properties properties) {
    }

    @Override
    public Properties getDefaultProperties() {
        return new Properties();
    }

    @Override
    public ExtensionPermission[] getExtensionPermissions() {
        return new ExtensionPermission[] {
                new ExtensionPermission(FivoServletInterface.PLUGIN_POINT, FivoServletInterface.PERMISSION_READ, "Read the Fivo plugin's status, records and lineage.", new String[] { "fivoStatus", "fivoRecords", "fivoLineageNext", "fivoLineagePrevious" }, new String[] {}),
                new ExtensionPermission(FivoServletInterface.PLUGIN_POINT, FivoServletInterface.PERMISSION_RULES, "Send a rule set to the Fivo plugin. Only a set signed by Fivo is taken.", new String[] { "fivoRules" }, new String[] {}) };
    }
}
