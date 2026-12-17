/*
 * Copyright (c) 2023, WSO2 LLC. (http://www.wso2.org) All Rights Reserved.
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

import com.ibm.mq.MQException;
import com.ibm.mq.MQTopic;
import io.ballerina.lib.ibm.ibmmq.config.QueueManagerConfiguration;
import io.ballerina.lib.ibm.ibmmq.observability.IbmMqEventObserver;
import io.ballerina.lib.ibm.ibmmq.observability.IbmMqTracingUtil;
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObserverContext;

import javax.jms.Connection;
import javax.jms.JMSException;
import javax.jms.Message;
import javax.jms.MessageProducer;
import javax.jms.Session;

import static io.ballerina.lib.ibm.ibmmq.CommonUtils.createError;
import static io.ballerina.lib.ibm.ibmmq.CommonUtils.getJmsMessageFromBMessage;
import static io.ballerina.lib.ibm.ibmmq.Constants.IBMMQ_ERROR;
import static io.ballerina.lib.ibm.ibmmq.QueueManager.QUEUE_MNG_CONFIG;

/**
 * Representation of {@link com.ibm.mq.MQTopic} with utility methods to invoke as inter-op functions.
 */
public class Topic {
    private static final String NATIVE_CONNECTION = "native.connection";
    private static final String NATIVE_SESSION = "native.session";
    private static final String NATIVE_PRODUCER = "native.producer";
    private static final String NATIVE_JMS_LINK = "native.jms.link";
    private static final String KIND = "topic";

    @SuppressWarnings("unchecked")
    public static Object put(Environment environment, BObject topicObject, BMap message, long options) {
        MQTopic topic = (MQTopic) topicObject.getNativeData(Constants.NATIVE_TOPIC);
        return DestinationOperations.put(environment, topicObject, topic, (BMap<BString, Object>) message, options,
                KIND, true);
    }

    public static Object get(Environment environment, BObject topicObject, BMap<BString, Object> bGetMsgOptions) {
        MQTopic topic = (MQTopic) topicObject.getNativeData(Constants.NATIVE_TOPIC);
        return DestinationOperations.get(environment, topicObject, topic, bGetMsgOptions, KIND);
    }

    public static Object close(Environment env, BObject topicObject) {
        MQTopic topic = (MQTopic) topicObject.getNativeData(Constants.NATIVE_TOPIC);
        return DestinationOperations.close(env, topicObject, topic, KIND);
    }

    public static Object send(Environment env, BObject topicObject, BMap<BString, Object> message) {
        IbmMqEventObserver observer = IbmMqEventObserver.of(topicObject);
        ObserverContext observerContext = IbmMqTracingUtil.startCall(env, observer);
        try {
            MQTopic mqTopic = (MQTopic) topicObject.getNativeData(Constants.NATIVE_TOPIC);
            Session session = getSession(topicObject);
            MessageProducer producer = getProducer(session, topicObject, mqTopic.getName());
            Message jmsMessage = getJmsMessageFromBMessage(session, message);
            IbmMqTracingUtil.injectTraceContext(observerContext, jmsMessage);
            producer.send(jmsMessage);
            long size = CommonUtils.getPayloadSize(message);
            IbmMqTracingUtil.tracePublish(observerContext, jmsMessage, size);
            observer.published(true, size);
            jmsLink(topicObject).linkState(true);
        } catch (JMSException | MQException e) {
            observer.published(false, 0);
            jmsLink(topicObject).failed(e);
            return createError(IBMMQ_ERROR,
                    String.format("Error occurred while creating the topic: %s", e.getMessage()), e);
        } catch (BError e) {
            observer.published(false, 0);
            throw e;
        }
        return null;
    }

    private static MessageProducer getProducer(Session session, BObject topicObject, String topicName)
            throws JMSException {
        if (topicObject.getNativeData(NATIVE_PRODUCER) != null) {
            return (MessageProducer) topicObject.getNativeData(NATIVE_PRODUCER);
        }
        MessageProducer producer = session.createProducer(session.createTopic(topicName));
        topicObject.addNativeData(NATIVE_PRODUCER, producer);
        return producer;
    }

    private static Session getSession(BObject topicObject) throws JMSException {
        if (topicObject.getNativeData(NATIVE_SESSION) != null) {
            return (Session) topicObject.getNativeData(NATIVE_SESSION);
        }
        Connection connection = getConnection(topicObject);
        Session session = connection.createSession();
        topicObject.addNativeData(NATIVE_SESSION, session);
        return session;
    }

    private static Connection getConnection(BObject topicObject) {
        if (topicObject.getNativeData(NATIVE_CONNECTION) != null) {
            return (Connection) topicObject.getNativeData(NATIVE_CONNECTION);
        }
        QueueManagerConfiguration queueMngConfig = (QueueManagerConfiguration) topicObject
                .getNativeData(QUEUE_MNG_CONFIG);
        Connection connection = CommonUtils.getJmsConnection(queueMngConfig);
        topicObject.addNativeData(NATIVE_CONNECTION, connection);
        // The JMS connection of send is a link of its own, apart from the queue manager's connection
        IbmMqEventObserver jmsLink = IbmMqEventObserver.of(topicObject).separateConnection();
        topicObject.addNativeData(NATIVE_JMS_LINK, jmsLink);
        jmsLink.linkState(true);
        return connection;
    }

    // The observer of the JMS connection's link, or one that records nothing before the connection exists
    private static IbmMqEventObserver jmsLink(BObject topicObject) {
        Object jmsLink = topicObject.getNativeData(NATIVE_JMS_LINK);
        return jmsLink instanceof IbmMqEventObserver observer ? observer : IbmMqEventObserver.of(null);
    }
}
