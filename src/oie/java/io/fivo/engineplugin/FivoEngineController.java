/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import com.mirth.connect.donkey.model.message.RawMessage;
import com.mirth.connect.donkey.server.channel.ChannelException;
import com.mirth.connect.donkey.server.channel.DispatchResult;
import com.mirth.connect.donkey.server.message.batch.BatchMessageException;
import com.mirth.connect.donkey.server.message.batch.ResponseHandler;

/**
 * OIE 4.7.0: the four-argument handoff method calls the five-argument one, so only that one is
 * overridden; overriding both would record a handoff twice.
 */
public class FivoEngineController extends FivoEngineControllerBase {

    public FivoEngineController() {
        super();
    }

    @Override
    public DispatchResult dispatchRawMessage(String channelId, RawMessage rawMessage, boolean force, boolean canBatch, ResponseHandler responseHandler) throws ChannelException, BatchMessageException {
        DispatchResult result = super.dispatchRawMessage(channelId, rawMessage, force, canBatch, responseHandler);
        afterDispatch(channelId, rawMessage, result);
        return result;
    }
}
