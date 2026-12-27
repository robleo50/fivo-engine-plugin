/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import java.util.Calendar;

import com.mirth.connect.client.core.ControllerException;
import com.mirth.connect.model.Channel;
import com.mirth.connect.model.ServerEventContext;
import com.mirth.connect.server.controllers.DefaultChannelController;

/**
 * Takes the channel controller's place to see every save of a channel, whichever program made it,
 * and a configuration restore. Watch only: the engine's own save always runs, with its own answer
 * and its own errors; the plugin looks at what was stored afterwards and never refuses.
 */
public class FivoChannelController extends DefaultChannelController {

    public FivoChannelController() {
        super();
    }

    @Override
    public synchronized boolean updateChannel(Channel channel, ServerEventContext context, boolean override, Calendar dateStartEdit) throws ControllerException {
        Integer before = null;
        boolean known = false;
        try {
            Channel old = channel == null ? null : getChannelById(channel.getId());
            before = old == null ? null : Integer.valueOf(old.getRevision());
            known = true;
        } catch (Throwable t) {
            Fivo.error("save", t);
        }
        boolean stored = super.updateChannel(channel, context, override, dateStartEdit);
        if (stored && known) {
            long start = System.nanoTime();
            try {
                FivoCore core = Fivo.core();
                if (core != null && core.enabled()) {
                    Channel now = getChannelById(channel.getId());
                    // the engine answers "done" for a save that changes nothing: no new revision, no record
                    if (now != null && (before == null || now.getRevision() != before.intValue())) {
                        boolean system = context == ServerEventContext.SYSTEM_USER_EVENT_CONTEXT;
                        Integer user = system || context == null ? null : context.getUserId();
                        // what the rules read is the channel as the engine stored it, not what was sent
                        final Channel saved = now;
                        core.saved(channel.getId(), user, system, now.getRevision(), before == null, () -> ChannelReader.read(saved));
                    }
                    core.saves.incrementAndGet();
                    core.saveNanos.addAndGet(System.nanoTime() - start);
                }
            } catch (Throwable t) {
                Fivo.error("save", t);
            }
        }
        return stored;
    }
}
