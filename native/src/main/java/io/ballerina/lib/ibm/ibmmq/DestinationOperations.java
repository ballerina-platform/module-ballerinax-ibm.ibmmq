/*
 * Copyright (c) 2026, WSO2 LLC. (http://www.wso2.org).
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package io.ballerina.lib.ibm.ibmmq;

import com.ibm.mq.MQDestination;
import com.ibm.mq.MQException;
import com.ibm.mq.MQGetMessageOptions;
import com.ibm.mq.MQMessage;
import com.ibm.mq.MQPutMessageOptions;
import com.ibm.mq.constants.CMQC;
import io.ballerina.lib.ibm.ibmmq.config.GetMessageOptions;
import io.ballerina.lib.ibm.ibmmq.observability.IbmMqEventObserver;
import io.ballerina.lib.ibm.ibmmq.observability.IbmMqTracingUtil;
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObserverContext;

import java.util.Map;
import java.util.function.Supplier;

import static io.ballerina.lib.ibm.ibmmq.CommonUtils.createError;
import static io.ballerina.lib.ibm.ibmmq.Constants.IBMMQ_ERROR;

/**
 * The put and get of a queue or topic, observed: each is tagged on the runtime's span of the call, carries the trace
 * context in the message properties and is counted in the {@code event_*} metrics.
 *
 * @since 1.5.0
 */
final class DestinationOperations {

    private DestinationOperations() {
    }

    /**
     * Puts a message to a queue or topic.
     *
     * @param kind     the destination kind in error messages: {@code queue} or {@code topic}
     * @param catchAll whether any exception of the put is returned as an error, not only an {@code MQException}
     */
    static Object put(Environment environment, BObject destinationObject, MQDestination destination,
                      BMap<BString, Object> message, long options, String kind, boolean catchAll) {
        IbmMqEventObserver observer = IbmMqEventObserver.of(destinationObject);
        ObserverContext observerContext = IbmMqTracingUtil.startCall(environment, observer);
        MQMessage mqMessage;
        try {
            mqMessage = CommonUtils.getMqMessageFromBMessage(message);
        } catch (BError e) {
            observer.published(false, 0);
            throw e;
        }
        IbmMqTracingUtil.injectTraceContext(observerContext, mqMessage, message);
        long size = CommonUtils.getPayloadSize(message);
        MQPutMessageOptions pmo = new MQPutMessageOptions();
        pmo.options = (int) options;
        if (catchAll) {
            return environment.yieldAndRun(() -> {
                try {
                    return putMessage(observer, observerContext, destination, mqMessage, pmo, size);
                } catch (Exception e) {
                    return putFailed(observer, kind, e);
                }
            });
        }
        return environment.yieldAndRun(() -> {
            boolean recorded = false;
            try {
                Object result = putMessage(observer, observerContext, destination, mqMessage, pmo, size);
                recorded = true;
                return result;
            } catch (MQException e) {
                recorded = true;
                return putFailed(observer, kind, e);
            } finally {
                if (!recorded) {
                    // Any other exception goes to the caller as before; the message was not put
                    observer.published(false, 0);
                }
            }
        });
    }

    private static Object putMessage(IbmMqEventObserver observer, ObserverContext observerContext,
                                     MQDestination destination, MQMessage mqMessage, MQPutMessageOptions pmo,
                                     long size) throws MQException {
        destination.put(mqMessage, pmo);
        IbmMqTracingUtil.tracePublish(observerContext, mqMessage, size);
        observer.published(true, size);
        observer.linkState(true);
        return null;
    }

    private static BError putFailed(IbmMqEventObserver observer, String kind, Exception e) {
        observer.published(false, 0);
        observer.failed(e);
        return createError(IBMMQ_ERROR,
                String.format("Error occurred while putting a message to the %s: %s", kind, e.getMessage()), e);
    }

    /**
     * Gets a message from a queue or topic, or {@code null} when there is none.
     *
     * @param kind the destination kind in error messages: {@code queue} or {@code topic}
     */
    static Object get(Environment environment, BObject destinationObject, MQDestination destination,
                      BMap<BString, Object> bGetMsgOptions, String kind) {
        IbmMqEventObserver observer = IbmMqEventObserver.of(destinationObject);
        ObserverContext observerContext = IbmMqTracingUtil.startCall(environment, observer);
        GetMessageOptions getMsgOptions = new GetMessageOptions(bGetMsgOptions);
        MQMessage mqMessage = CommonUtils.getMqMessage(getMsgOptions.matchOptions());
        MQGetMessageOptions mqGetMsgOptions = CommonUtils.getMqGetMsgOptions(getMsgOptions);
        return environment.yieldAndRun(() -> {
            try {
                destination.get(mqMessage, mqGetMsgOptions);
            } catch (MQException e) {
                if (e.reasonCode == CMQC.MQRC_NO_MSG_AVAILABLE) {
                    // The queue manager answered, so the link is up
                    observer.linkState(true);
                    return null;
                }
                observer.failed(e);
                return createError(IBMMQ_ERROR, String.format(
                        "Error occurred while getting a message from the %s: %s", kind, e.getMessage()), e);
            }
            observer.linkState(true);
            boolean browsed = IbmMqEventObserver.isBrowse(mqGetMsgOptions.options);
            boolean syncpoint = IbmMqEventObserver.isSyncpoint(mqGetMsgOptions.options, mqMessage.persistence);
            Map<String, String> publishContext = IbmMqTracingUtil.traceHeadersOf(mqMessage);
            BMap<BString, Object> bMessage;
            try {
                bMessage = CommonUtils.getBMessageFromMQMessage(environment.getRuntime(), mqMessage);
            } catch (BError e) {
                // The message was taken, but cannot be given to the application
                observer.gotMessage(0, browsed, syncpoint, null);
                observer.skipped();
                throw e;
            }
            long size = CommonUtils.getPayloadSize(bMessage);
            Map<String, String> getContext = IbmMqTracingUtil.traceGet(observerContext, mqMessage, publishContext,
                    size);
            observer.gotMessage(size, browsed, syncpoint, getContext);
            return bMessage;
        });
    }

    /**
     * Closes a queue or topic.
     */
    static Object close(Environment environment, BObject destinationObject, MQDestination destination,
                        String kind) {
        return close(environment, destinationObject, destination, kind, () -> null);
    }

    /**
     * Closes a queue or topic, and then what else it opened, such as a topic's JMS connection. That is closed even
     * when the destination's close fails; its own error is returned only when the destination closed.
     */
    static Object close(Environment environment, BObject destinationObject, MQDestination destination,
                        String kind, Supplier<BError> closeOthers) {
        IbmMqTracingUtil.startCall(environment, IbmMqEventObserver.of(destinationObject));
        return environment.yieldAndRun(() -> {
            try {
                destination.close();
            } catch (MQException e) {
                closeOthers.get();
                return createError(IBMMQ_ERROR,
                        String.format("Error occurred while closing the %s: %s", kind, e.getMessage()), e);
            }
            return closeOthers.get();
        });
    }
}
