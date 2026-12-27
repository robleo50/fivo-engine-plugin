/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.mirth.connect.donkey.model.channel.ConnectorProperties;
import com.mirth.connect.model.Channel;
import com.mirth.connect.model.ChannelMetadata;
import com.mirth.connect.model.ChannelPruningSettings;
import com.mirth.connect.model.Connector;
import com.mirth.connect.model.InvalidConnectorPluginProperties;
import com.mirth.connect.server.controllers.ControllerFactory;

/**
 * Reads a channel's settings into plain maps for the guard, by field name: the names Fivo sees in
 * the engine's JSON. The maps live only until the rules have run; nothing of them is recorded.
 */
final class ChannelReader {
    private ChannelReader() {
    }

    static Guard.Input read(Channel channel) {
        Guard.Input in = new Guard.Input();
        in.channelId = channel.getId();
        try {
            // the engine keeps a channel's pruning settings beside the channel, not in it
            ChannelMetadata metadata = ControllerFactory.getFactory().createConfigurationController().getChannelMetadata().get(channel.getId());
            ChannelPruningSettings pruning = metadata == null ? null : metadata.getPruningSettings();
            if (pruning != null) {
                in.pruneMetaDataDays = pruning.getPruneMetaDataDays();
                in.pruneContentDays = pruning.getPruneContentDays();
            }
        } catch (RuntimeException e) {
            // no pruning settings: the retention rule has nothing to say
        }
        if (channel.getSourceConnector() != null) {
            in.connectors.add(connector(channel.getSourceConnector(), 0));
        }
        if (channel.getDestinationConnectors() != null) {
            for (Connector c : channel.getDestinationConnectors()) {
                in.connectors.add(connector(c, c.getMetaDataId() == null ? -1 : c.getMetaDataId().intValue()));
            }
        }
        return in;
    }

    private static Guard.Connector connector(Connector c, int number) {
        Guard.Connector out = new Guard.Connector();
        out.number = number;
        out.transport = c.getTransportName();
        ConnectorProperties props = c.getProperties();
        out.properties = props == null ? null : fields(props, 0);
        return out;
    }

    private static final Pattern ROOT = Pattern.compile("^\\s*<([A-Za-z0-9_.$]+)[\\s>]");
    private static final Pattern SIMPLE = Pattern.compile("<([A-Za-z0-9_]+)>([^<]*)</\\1>");

    /** The plain values of settings the engine kept as XML text, under the settings' class name. */
    private static void unknownPlugin(String xml, Map<String, Object> plugins) {
        if (xml == null) {
            return;
        }
        Matcher root = ROOT.matcher(xml);
        if (!root.find()) {
            return;
        }
        Map<String, Object> values = new LinkedHashMap<String, Object>();
        Matcher m = SIMPLE.matcher(xml);
        while (m.find()) {
            values.put(m.group(1), m.group(2).trim());
        }
        plugins.put(root.group(1), values);
    }

    private static Map<String, Object> fields(Object o, int depth) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        for (Class<?> k = o.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || Modifier.isTransient(f.getModifiers()) || map.containsKey(f.getName())) {
                    continue;
                }
                Object v;
                try {
                    f.setAccessible(true);
                    v = f.get(o);
                } catch (Throwable t) {
                    continue;
                }
                if (v instanceof String || v instanceof Number || v instanceof Boolean) {
                    map.put(f.getName(), v);
                } else if (v instanceof Enum) {
                    map.put(f.getName(), ((Enum<?>) v).name());
                } else if ("pluginProperties".equals(f.getName()) && v instanceof Collection) {
                    Map<String, Object> plugins = new LinkedHashMap<String, Object>();
                    for (Object p : (Collection<?>) v) {
                        if (p instanceof InvalidConnectorPluginProperties) {
                            // settings of a plugin this engine does not have: the engine keeps them as text
                            unknownPlugin(((InvalidConnectorPluginProperties) p).getPropertiesXml(), plugins);
                        } else if (p != null) {
                            plugins.put(p.getClass().getName(), fields(p, depth + 1));
                        }
                    }
                    map.put(f.getName(), plugins);
                } else if (v != null && depth < 2 && v.getClass().getName().startsWith("com.mirth.connect.")) {
                    map.put(f.getName(), fields(v, depth + 1));
                }
            }
        }
        return map;
    }
}
