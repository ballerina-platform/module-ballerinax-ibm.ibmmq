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
import io.ballerina.lib.ibm.ibmmq.observability.IbmMqPendingSettlements;
import io.ballerina.lib.ibm.ibmmq.observability.IbmMqTracingUtil;
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObserverContext;

import java.util.Objects;

import javax.jms.JMSException;
import javax.jms.Message;
import javax.jms.Session;

import static io.ballerina.lib.ibm.ibmmq.CommonUtils.createError;
import static io.ballerina.lib.ibm.ibmmq.Constants.IBMMQ_ERROR;

/**
 * Native class for the Ballerina IBM MQ Caller.
 *
 * @since 1.3.0
 */
public class Caller {
    static final String NATIVE_MESSAGE = "native.message";
    static final String NATIVE_SESSION = "native.session";

    private Caller() {
    }

    public static Object commit(Environment env, BObject caller) {
        Session nativeSession = (Session) caller.getNativeData(NATIVE_SESSION);
        IbmMqEventObserver observer = IbmMqEventObserver.of(caller);
        ObserverContext observerContext = IbmMqTracingUtil.startCall(env, observer);
        JMSException failure = null;
        IbmMqPendingSettlements.Drained drained;
        // The commit and its record run together, so a stop of the session cannot release what it settled
        synchronized (observer.settlementLock()) {
            try {
                nativeSession.commit();
            } catch (JMSException exception) {
                failure = exception;
            }
            drained = observer.transactionEnded(true, failure);
        }
        IbmMqTracingUtil.traceTransaction(observerContext, drained, true, failure != null);
        if (failure != null) {
            return createError(IBMMQ_ERROR,
                    String.format("Error while committing the transaction: %s", failure.getMessage()), failure);
        }
        observer.linkState(true);
        return null;
    }

    public static Object rollback(Environment env, BObject caller) {
        Session nativeSession = (Session) caller.getNativeData(NATIVE_SESSION);
        IbmMqEventObserver observer = IbmMqEventObserver.of(caller);
        ObserverContext observerContext = IbmMqTracingUtil.startCall(env, observer);
        JMSException failure = null;
        IbmMqPendingSettlements.Drained drained;
        // The queue manager backs out an unfinished transaction, so its messages are released either way
        synchronized (observer.settlementLock()) {
            try {
                nativeSession.rollback();
            } catch (JMSException exception) {
                failure = exception;
            }
            drained = observer.transactionEnded(false, failure);
        }
        IbmMqTracingUtil.traceTransaction(observerContext, drained, false, failure != null);
        if (failure != null) {
            return createError(IBMMQ_ERROR,
                    String.format("Error while rolling back the transaction: %s", failure.getMessage()), failure);
        }
        observer.linkState(true);
        return null;
    }

    public static Object acknowledge(Environment env, BObject caller, BMap<BString, Object> message) {
        IbmMqEventObserver callerObserver = IbmMqEventObserver.of(caller);
        ObserverContext observerContext = IbmMqTracingUtil.startCall(env, callerObserver);
        Object nativeMessage = message.getNativeData(NATIVE_MESSAGE);
        if (Objects.isNull(nativeMessage)) {
            return null;
        }
        Message jmsMessage = (Message) nativeMessage;
        // JMS acknowledges the session the message was delivered on, which may not be the Caller's
        IbmMqEventObserver observer = IbmMqEventObserver.ofMessage(message, callerObserver);
        JMSException failure = null;
        IbmMqPendingSettlements.Drained drained;
        synchronized (observer.settlementLock()) {
            try {
                jmsMessage.acknowledge();
            } catch (JMSException exception) {
                failure = exception;
            }
            drained = observer.acknowledged(failure);
        }
        IbmMqTracingUtil.traceAcknowledge(observerContext, drained, jmsMessage, failure != null);
        if (failure != null) {
            return createError(IBMMQ_ERROR,
                    String.format("Error occurred while sending acknowledgement for the message: %s",
                            failure.getMessage()), failure);
        }
        return null;
    }
}
