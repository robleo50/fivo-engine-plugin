/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import javax.ws.rs.Consumes;
import javax.ws.rs.GET;
import javax.ws.rs.POST;
import javax.ws.rs.Path;
import javax.ws.rs.Produces;
import javax.ws.rs.QueryParam;
import javax.ws.rs.core.MediaType;

import com.mirth.connect.client.core.ClientException;
import com.mirth.connect.client.core.Operation.ExecuteType;
import com.mirth.connect.client.core.api.BaseServletInterface;
import com.mirth.connect.client.core.api.MirthOperation;
import com.mirth.connect.client.core.api.Param;

/**
 * The plugin's five calls, on the engine's own API behind the engine's sign-in. Every answer is
 * JSON sent as text, so no class of the plugin passes through the engine's serializer. None of the
 * calls is written to the engine's event log: a rule set and a read every ten seconds do not
 * belong there, and the plugin keeps its own record.
 */
@Path("/extensions/fivo")
public interface FivoServletInterface extends BaseServletInterface {
    public static final String PLUGIN_POINT = "Fivo";
    public static final String PERMISSION_READ = "Fivo read";
    public static final String PERMISSION_RULES = "Fivo rules";

    @GET
    @Path("/status")
    @Produces(MediaType.TEXT_PLAIN)
    @MirthOperation(name = "fivoStatus", display = "Get Fivo plugin status", permission = PERMISSION_READ, type = ExecuteType.ASYNC, auditable = false)
    public String getStatus() throws ClientException;

    @GET
    @Path("/records")
    @Produces(MediaType.TEXT_PLAIN)
    @MirthOperation(name = "fivoRecords", display = "Get Fivo plugin records", permission = PERMISSION_READ, type = ExecuteType.ASYNC, auditable = false)
    public String getRecords(@Param("after") @QueryParam("after") String after, @Param("limit") @QueryParam("limit") String limit) throws ClientException;

    @POST
    @Path("/rules")
    @Consumes(MediaType.TEXT_PLAIN)
    @Produces(MediaType.TEXT_PLAIN)
    @MirthOperation(name = "fivoRules", display = "Send Fivo plugin rules", permission = PERMISSION_RULES, type = ExecuteType.ASYNC, auditable = false)
    public String postRules(@Param(value = "body", excludeFromAudit = true) String body) throws ClientException;

    @GET
    @Path("/lineage/next")
    @Produces(MediaType.TEXT_PLAIN)
    @MirthOperation(name = "fivoLineageNext", display = "Get what a message became", permission = PERMISSION_READ, type = ExecuteType.ASYNC, auditable = false)
    public String getLineageNext(@Param("channel_id") @QueryParam("channel_id") String channelId, @Param("message_id") @QueryParam("message_id") String messageId, @Param("limit") @QueryParam("limit") String limit) throws ClientException;

    @GET
    @Path("/lineage/previous")
    @Produces(MediaType.TEXT_PLAIN)
    @MirthOperation(name = "fivoLineagePrevious", display = "Get where a message came from", permission = PERMISSION_READ, type = ExecuteType.ASYNC, auditable = false)
    public String getLineagePrevious(@Param("channel_id") @QueryParam("channel_id") String channelId, @Param("message_id") @QueryParam("message_id") String messageId, @Param("limit") @QueryParam("limit") String limit) throws ClientException;
}
