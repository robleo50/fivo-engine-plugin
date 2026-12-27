/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.mozilla.javascript.Context;
import org.mozilla.javascript.ScriptRuntime;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;
import org.mozilla.javascript.Wrapper;

import com.mirth.connect.donkey.model.channel.DebugOptions;
import com.mirth.connect.donkey.model.message.RawMessage;
import com.mirth.connect.donkey.server.channel.DispatchResult;
import com.mirth.connect.model.ServerEventContext;
import com.mirth.connect.server.channel.ChannelTaskHandler;
import com.mirth.connect.server.controllers.DonkeyEngineController;
import com.mirth.connect.userutil.ImmutableConnectorMessage;

/**
 * Takes the engine controller's place to see a deploy and a message passing from one channel to
 * another. The engine's own method always runs first; this class only looks at what came back,
 * and nothing it does can stop a deploy or a message. The subclass of each engine family
 * overrides the handoff method that family's callers end in.
 */
public abstract class FivoEngineControllerBase extends DonkeyEngineController {

    protected FivoEngineControllerBase() {
        super();
    }

    @Override
    public void deployChannels(Set<String> channelIds, ServerEventContext context, ChannelTaskHandler handler, DebugOptions debugOptions) {
        List<String> ids = null;
        try {
            ids = channelIds == null ? null : new ArrayList<String>(channelIds);
        } catch (Throwable t) {
            Fivo.error("deploy", t);
        }
        super.deployChannels(channelIds, context, handler, debugOptions);
        try {
            FivoCore core = Fivo.core();
            if (core != null && ids != null) {
                boolean system = context == ServerEventContext.SYSTEM_USER_EVENT_CONTEXT;
                core.deployed(ids, system || context == null ? null : context.getUserId(), system);
            }
        } catch (Throwable t) {
            Fivo.error("deploy", t);
        }
    }

    /** Called after the engine's own handoff returned. Never throws. */
    protected final void afterDispatch(String targetChannelId, RawMessage rawMessage, DispatchResult result) {
        long start = System.nanoTime();
        try {
            FivoCore core = Fivo.core();
            if (core == null || !core.enabled()) {
                return;
            }
            byte kind;
            String sourceChannel = null;
            Long sourceMessage = null;
            Context cx = Context.getCurrentContext();
            if (cx != null) {
                // a script handed the message over: the calling message is in the script's scope
                kind = LineageStore.SCRIPT;
                Scriptable scope = null;
                try {
                    scope = ScriptRuntime.getTopCallScope(cx);
                } catch (RuntimeException e) {
                    scope = null;
                }
                if (scope != null) {
                    Object cm = unwrap(ScriptableObject.getProperty(scope, "connectorMessage"));
                    if (cm instanceof ImmutableConnectorMessage) {
                        ImmutableConnectorMessage m = (ImmutableConnectorMessage) cm;
                        sourceChannel = m.getChannelId();
                        sourceMessage = Long.valueOf(m.getMessageId());
                    } else {
                        Object id = unwrap(ScriptableObject.getProperty(scope, "channelId"));
                        if (id instanceof CharSequence) {
                            sourceChannel = id.toString();
                        }
                    }
                }
            } else {
                Map<String, Object> sourceMap = rawMessage == null ? null : rawMessage.getSourceMap();
                Object ch = sourceMap == null ? null : sourceMap.get("sourceChannelId");
                Object msg = sourceMap == null ? null : sourceMap.get("sourceMessageId");
                if (ch instanceof String) {
                    kind = LineageStore.WRITER;
                    sourceChannel = (String) ch;
                    if (msg instanceof Number) {
                        sourceMessage = Long.valueOf(((Number) msg).longValue());
                    }
                } else {
                    kind = LineageStore.OTHER;
                }
            }
            core.handoff(kind, sourceChannel, sourceMessage, targetChannelId, result == null ? null : Long.valueOf(result.getMessageId()), start);
        } catch (Throwable t) {
            Fivo.error("handoff", t);
        }
    }

    private static Object unwrap(Object o) {
        return o instanceof Wrapper ? ((Wrapper) o).unwrap() : o;
    }
}
