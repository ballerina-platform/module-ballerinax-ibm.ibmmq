/*
 * Copyright (c) 2025, WSO2 LLC. (http://www.wso2.org).
 *
 *  WSO2 LLC. licenses this file to you under the Apache License,
 *  Version 2.0 (the "License"); you may not use this file except
 *  in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing,
 *  software distributed under the License is distributed on an
 *  "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 *  KIND, either express or implied. See the License for the
 *  specific language governing permissions and limitations
 *  under the License.
 */

package io.ballerina.lib.ibm.ibmmq.listener;

import io.ballerina.lib.ibm.ibmmq.observability.IbmMqEventObserver;
import io.ballerina.lib.ibm.ibmmq.observability.IbmMqObservabilityConstants;
import io.ballerina.lib.ibm.ibmmq.observability.IbmMqTracingUtil;
import io.ballerina.runtime.api.Runtime;
import io.ballerina.runtime.api.concurrent.StrandMetadata;
import io.ballerina.runtime.api.creators.ValueCreator;
import io.ballerina.runtime.api.types.Parameter;
import io.ballerina.runtime.api.types.RemoteMethodType;
import io.ballerina.runtime.api.types.Type;
import io.ballerina.runtime.api.types.TypeTags;
import io.ballerina.runtime.api.utils.TypeUtils;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObserverContext;

import java.io.PrintStream;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import javax.jms.JMSException;
import javax.jms.Message;
import javax.jms.Session;

import static io.ballerina.lib.ibm.ibmmq.CommonUtils.createError;
import static io.ballerina.lib.ibm.ibmmq.Constants.BCALLER_NAME;
import static io.ballerina.lib.ibm.ibmmq.Constants.IBMMQ_ERROR;
import static io.ballerina.lib.ibm.ibmmq.ModuleUtils.getModule;
import static io.ballerina.lib.ibm.ibmmq.listener.Caller.NATIVE_SESSION;

/**
 * A {MessageDispatcher} dispatches JMS messages into the IBM MQ service.
 *
 * @since 1.3.0.
 */
public class MessageDispatcher {
    private static final PrintStream ERR_OUT = System.err;
    private static final String ON_ERROR_METHOD = "onError";
    private static final String ON_MESSAGE_METHOD = "onMessage";

    private final Runtime ballerinaRuntime;
    private final Service nativeService;
    private final Session session;
    private final IbmMqEventObserver observer;
    private final OnErrorCallback onErrorCallback = new OnErrorCallback();

    MessageDispatcher(Runtime ballerinaRuntime, Service nativeService, Session session,
                      IbmMqEventObserver observer) {
        this.ballerinaRuntime = ballerinaRuntime;
        this.nativeService = nativeService;
        this.session = session;
        this.observer = observer;
    }

    /**
     * Records a message the session received and creates the observer context of its handler run. Called by the
     * receiver right after the receive, under the session's settlement lock: JMS settles every message the session
     * consumed, so a settlement made meanwhile through another Caller already includes this one, and must find it
     * recorded.
     *
     * @return the observer context of the handler run, or {@code null} when observability is off
     */
    ObserverContext registerDelivery(Message message) {
        // The body is read for its size once, for the metrics and the handler span, and only when observed
        long payloadSize = observer.isEnabled() ? IbmMqTracingUtil.payloadSize(message) : 0;
        ObserverContext handlerContext = IbmMqTracingUtil.createHandlerContext(observer,
                IbmMqObservabilityConstants.HANDLER_ON_MESSAGE, message, payloadSize);
        observer.delivered(payloadSize, handlerContext);
        return handlerContext;
    }

    /**
     * Dispatches a message the receiver registered with {@link #registerDelivery(Message)} to the service.
     */
    public void onMessage(Message message, ObserverContext handlerContext, OnMsgCallback onMsgCallback) {
        Thread.startVirtualThread(() -> {
            Object[] params;
            try {
                params = getOnMessageParams(message);
            } catch (JMSException | BError e) {
                // The message cannot be converted to an ibmmq:Message, so the service never gets it
                observer.skipped();
                onMsgCallback.notifyFailure(e instanceof BError bError ? bError
                        : createError(IBMMQ_ERROR, "Failed to map the message", e));
                onError(e);
                return;
            }
            boolean isConcurrentSafe = nativeService.isOnMessageMethodIsolated();
            StrandMetadata metadata = new StrandMetadata(isConcurrentSafe,
                    IbmMqTracingUtil.strandProperties(handlerContext));
            CallOutcome outcome = callOnNewThread(() -> ballerinaRuntime.callMethod(
                    nativeService.getConsumerService(), ON_MESSAGE_METHOD, metadata, params));
            if (outcome.failure() == null) {
                onMsgCallback.notifySuccess(outcome.result());
                return;
            }
            BError failure = outcome.failure() instanceof BError bError ? bError
                    : createError(IBMMQ_ERROR, "Failed to dispatch the message", outcome.failure());
            onMsgCallback.notifyFailure(failure);
            onError(failure);
        });
    }

    private Object[] getOnMessageParams(Message message) throws JMSException {
        Parameter[] parameters = this.nativeService.getOnMessageMethod().getParameters();
        Object[] args = new Object[parameters.length];
        int idx = 0;
        for (Parameter param: parameters) {
            Type referredType = TypeUtils.getReferredType(param.type);
            switch (referredType.getTag()) {
                case TypeTags.OBJECT_TYPE_TAG:
                    args[idx++] = getCaller();
                    break;
                case TypeTags.RECORD_TYPE_TAG:
                    BMap<BString, Object> bMessage = MessageMapper.toBallerinaMessage(message);
                    // An acknowledge of this message is recorded against this service's session
                    observer.attachToMessage(bMessage);
                    args[idx++] = bMessage;
                    break;
            }
        }
        return args;
    }

    private BObject getCaller() {
        BObject caller = ValueCreator.createObjectValue(getModule(), BCALLER_NAME);
        caller.addNativeData(NATIVE_SESSION, session);
        observer.shareWith(caller);
        return caller;
    }

    public void onError(Throwable t) {
        Thread.startVirtualThread(() -> {
            try {
                ERR_OUT.println("Unexpected error occurred while message processing: " + t.getMessage());
                Optional<RemoteMethodType> onError = nativeService.getOnError();
                if (onError.isEmpty()) {
                    t.printStackTrace();
                    return;
                }
                BError error = createError(IBMMQ_ERROR, "Failed to fetch the message", t);
                boolean isConcurrentSafe = nativeService.isOnErrorMethodIsolated();
                ObserverContext errorContext = IbmMqTracingUtil.createHandlerContext(observer,
                        IbmMqObservabilityConstants.HANDLER_ON_ERROR, null);
                StrandMetadata metadata = new StrandMetadata(isConcurrentSafe,
                        IbmMqTracingUtil.strandProperties(errorContext));
                CallOutcome outcome = callOnNewThread(() -> ballerinaRuntime.callMethod(
                        nativeService.getConsumerService(), ON_ERROR_METHOD, metadata, error));
                if (outcome.failure() == null) {
                    onErrorCallback.notifySuccess(outcome.result());
                } else {
                    onErrorCallback.notifyFailure(outcome.failure() instanceof BError bError ? bError
                            : createError(IBMMQ_ERROR, "Failed to dispatch the error", outcome.failure()));
                }
            } catch (BError err) {
                onErrorCallback.notifyFailure(err);
            }
        });
    }

    /**
     * What a service call returned, or what it threw.
     *
     * @param result  the value the service method returned
     * @param failure what the call threw, such as a panic of the service, or {@code null}
     */
    record CallOutcome(Object result, Throwable failure) {
    }

    /**
     * Calls the service from a new virtual thread and waits for it. Building the arguments (the Caller, the message
     * record, the error) runs Ballerina code, which leaves a strand on the calling thread; the runtime would reuse that
     * strand and ignore the observer context in the strand properties, so the handler span would start a new trace
     * without the connector's tags. What the call returns or throws is kept unchanged in the outcome.
     */
    static CallOutcome callOnNewThread(Supplier<Object> call) {
        AtomicReference<CallOutcome> outcome = new AtomicReference<>();
        Thread thread = Thread.ofVirtual().name("ibmmq-service-call").start(() -> {
            try {
                outcome.set(new CallOutcome(call.get(), null));
            } catch (Throwable t) {
                outcome.set(new CallOutcome(null, t));
            }
        });
        boolean interrupted = false;
        while (true) {
            try {
                thread.join();
                break;
            } catch (InterruptedException e) {
                // The call is running and owns the message; wait for it, as the dispatch did before
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return outcome.get();
    }
}
