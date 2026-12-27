/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import javax.ws.rs.core.SecurityContext;

import com.mirth.connect.client.core.api.MirthApiException;
import com.mirth.connect.server.api.MirthServlet;

/** The five calls. Each hands the core's JSON text back as it is. */
public class FivoServlet extends MirthServlet implements FivoServletInterface {

    public FivoServlet(@Context HttpServletRequest request, @Context SecurityContext sc) {
        super(request, sc, PLUGIN_POINT);
    }

    private static FivoCore core() {
        FivoCore core = Fivo.core();
        if (core == null) {
            throw new MirthApiException(Response.status(503).type(MediaType.TEXT_PLAIN).entity("{\"error\":\"not_started\"}").build());
        }
        return core;
    }

    private static String answer(FivoCore.Answer a) {
        if (a.status != 200) {
            throw new MirthApiException(Response.status(a.status).type(MediaType.TEXT_PLAIN).entity(a.body).build());
        }
        return a.body;
    }

    @Override
    public String getStatus() {
        return core().statusJson();
    }

    @Override
    public String getRecords(String after, String limit) {
        return answer(core().records(after, limit));
    }

    @Override
    public String postRules(String body) {
        return answer(core().rules(body));
    }

    @Override
    public String getLineageNext(String channelId, String messageId, String limit) {
        return answer(core().lineage(true, channelId, messageId, limit));
    }

    @Override
    public String getLineagePrevious(String channelId, String messageId, String limit) {
        return answer(core().lineage(false, channelId, messageId, limit));
    }
}
