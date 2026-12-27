/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import java.util.HashSet;
import java.util.Set;

import com.mirth.connect.donkey.model.event.Event;
import com.mirth.connect.donkey.server.event.EventType;
import com.mirth.connect.model.ServerEvent;
import com.mirth.connect.server.event.EventListener;

/**
 * Copies from an engine event its name (as a fixed code), its result, the user's number and the
 * channel's id. The event's attributes are never read: they can hold a password or a patient id.
 * The engine hands events over on the listener's own thread, so nothing waits for this.
 */
public class FivoEventListener extends EventListener {

    @Override
    public Set<EventType> getEventTypes() {
        Set<EventType> types = new HashSet<EventType>();
        for (EventType t : EventType.values()) {
            if ("SERVER".equals(t.name())) {
                types.add(t);
            }
        }
        return types;
    }

    @Override
    protected void processEvent(Event event) {
        try {
            if (!(event instanceof ServerEvent)) {
                return;
            }
            FivoCore core = Fivo.core();
            if (core == null) {
                return;
            }
            ServerEvent e = (ServerEvent) event;
            int user = e.getUserId();
            core.event(e.getName(), e.getOutcome() == ServerEvent.Outcome.SUCCESS, user > 0 ? Integer.valueOf(user) : null, null);
        } catch (Throwable t) {
            Fivo.error("event", t);
        }
    }

    @Override
    protected void onShutdown() {
    }
}
