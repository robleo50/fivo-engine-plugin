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

/**
 * Mirth Connect 4.5.2: Channel Writer and script routing both end in the four-argument handoff method.
 */
public class FivoEngineController extends FivoEngineControllerBase {

    public FivoEngineController() {
        super();
    }

    @Override
    public DispatchResult dispatchRawMessage(String channelId, RawMessage rawMessage, boolean force, boolean canBatch) throws ChannelException, BatchMessageException {
        DispatchResult result = super.dispatchRawMessage(channelId, rawMessage, force, canBatch);
        afterDispatch(channelId, rawMessage, result);
        return result;
    }
}
