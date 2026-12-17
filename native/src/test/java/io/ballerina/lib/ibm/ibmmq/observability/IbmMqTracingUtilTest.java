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

package io.ballerina.lib.ibm.ibmmq.observability;

import com.ibm.mq.MQMessage;
import io.ballerina.runtime.observability.ObservabilityConstants;
import io.ballerina.runtime.observability.ObserverContext;
import org.testng.annotations.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.jms.BytesMessage;
import javax.jms.Message;
import javax.jms.TextMessage;

import static io.ballerina.lib.ibm.ibmmq.observability.IbmMqObservabilityConstants.NONE;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

/**
 * Tests the tracing helpers that need no span: trace context extraction from MQ and JMS messages, message identity
 * and size, span tags, span link identity and the pending settlements that settlement spans link to.
 */
public class IbmMqTracingUtilTest {

    private static final String TRACEPARENT = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    private static final String OTHER_TRACEPARENT = "00-0af7651916cd43dd8448eb211c80319c-00f067aa0ba902b7-01";

    @Test
    public void testTraceHeadersOfMqMessage() throws Exception {
        MQMessage message = new MQMessage();
        assertTrue(IbmMqTracingUtil.readTraceHeaders(message).isEmpty());
        message.setStringProperty("traceparent", TRACEPARENT);
        message.setStringProperty("tracestate", "vendor=value");
        Map<String, String> headers = IbmMqTracingUtil.readTraceHeaders(message);
        assertEquals(headers.get("traceparent"), TRACEPARENT);
        assertEquals(headers.get("tracestate"), "vendor=value");
        assertFalse(headers.containsKey("baggage"));
        assertTrue(IbmMqTracingUtil.readTraceHeaders(null).isEmpty());
        // With tracing off the properties are not read
        assertTrue(IbmMqTracingUtil.traceHeadersOf(message).isEmpty());
    }

    @Test
    public void testTraceHeadersOfJmsMessage() {
        Map<String, Object> properties = new HashMap<>();
        Message message = jmsMessage(Message.class, properties, null);
        assertTrue(IbmMqTracingUtil.traceHeadersOf(message).isEmpty());
        // Without a traceparent nothing is carried, even when other trace properties are present
        properties.put("tracestate", "vendor=value");
        assertTrue(IbmMqTracingUtil.traceHeadersOf(message).isEmpty());
        properties.put("traceparent", TRACEPARENT.getBytes(StandardCharsets.UTF_8));
        properties.put("baggage", "key=value");
        Map<String, String> headers = IbmMqTracingUtil.traceHeadersOf(message);
        assertEquals(headers.get("traceparent"), TRACEPARENT);
        assertEquals(headers.get("tracestate"), "vendor=value");
        assertEquals(headers.get("baggage"), "key=value");
        assertTrue(IbmMqTracingUtil.traceHeadersOf((Message) null).isEmpty());
    }

    @Test
    public void testDeliveryTags() {
        Map<String, Object> properties = new HashMap<>();
        properties.put("JMSXDeliveryCount", 3);
        TextMessage message = jmsMessage(TextMessage.class, properties, "héllo");
        Map<String, String> tags = IbmMqTracingUtil.deliveryTags(message);
        assertEquals(tags.get(IbmMqObservabilityConstants.TAG_EVENT_ID), "414d5120514d31202020202020202020");
        assertEquals(tags.get(IbmMqObservabilityConstants.TAG_EVENT_CORRELATION_ID), "order-7");
        assertEquals(tags.get(IbmMqObservabilityConstants.TAG_EVENT_CREATED), "1700000000000");
        assertEquals(tags.get(IbmMqObservabilityConstants.TAG_EVENT_SIZE), "6");
        assertEquals(tags.get(IbmMqObservabilityConstants.TAG_EVENT_REDELIVERY_COUNT), "2");
    }

    @Test
    public void testDeliveryTagsReuseAPayloadSizeAlreadyRead() {
        java.util.concurrent.atomic.AtomicInteger bodyReads = new java.util.concurrent.atomic.AtomicInteger();
        TextMessage message = ObservabilityTestSupport.stub(TextMessage.class, (proxy, method, args) -> {
            if ("getText".equals(method.getName())) {
                bodyReads.incrementAndGet();
                return "héllo";
            }
            return ObservabilityTestSupport.defaultValue(method.getReturnType());
        });
        assertEquals(IbmMqTracingUtil.deliveryTags(message, 6).get(IbmMqObservabilityConstants.TAG_EVENT_SIZE), "6");
        assertEquals(bodyReads.get(), 0, "the body was read again for its size");
        // Without a size, it is read from the body
        assertEquals(IbmMqTracingUtil.deliveryTags(message, -1).get(IbmMqObservabilityConstants.TAG_EVENT_SIZE), "6");
        assertEquals(bodyReads.get(), 1);
    }

    @Test
    public void testPayloadSize() {
        assertEquals(IbmMqTracingUtil.payloadSize(jmsMessage(TextMessage.class, Map.of(), "abc")), 3);
        assertEquals(IbmMqTracingUtil.payloadSize(jmsMessage(TextMessage.class, Map.of(), null)), 0);
        assertEquals(IbmMqTracingUtil.payloadSize(jmsMessage(BytesMessage.class, Map.of(), null)), 42);
        assertEquals(IbmMqTracingUtil.payloadSize(jmsMessage(Message.class, Map.of(), null)), 4);
        assertEquals(IbmMqTracingUtil.payloadSize(null), 0);
    }

    @Test
    public void testIds() {
        assertEquals(IbmMqTracingUtil.hexId(new byte[]{0x41, 0x4d, 0x00, (byte) 0xff}), "414d00ff");
        assertNull(IbmMqTracingUtil.hexId(new byte[24]));
        assertNull(IbmMqTracingUtil.hexId(null));
        assertEquals(IbmMqTracingUtil.jmsId("ID:414D5120"), "414d5120");
        assertEquals(IbmMqTracingUtil.jmsId("order-7"), "order-7");
        // An id the application set is kept exactly, case and all
        assertEquals(IbmMqTracingUtil.jmsId("Order-A"), "Order-A");
        assertEquals(IbmMqTracingUtil.jmsId("000"), "000");
        assertNull(IbmMqTracingUtil.jmsId("ID:000000"));
        assertNull(IbmMqTracingUtil.jmsId("ID:"));
        assertNull(IbmMqTracingUtil.jmsId(null));
    }

    @Test
    public void testStandardSpanTags() {
        IbmMqEventObserver listener = IbmMqEventObserver.connection(false, IbmMqObservabilityConstants.TYPE_LISTENER,
                "MQ.example.com", 1414, IbmMqEventObserver.Settlement.ON_DELIVERY);
        Map<String, String> tags = IbmMqTracingUtil.standardSpanTags(listener.forService("DEV.TOPIC.1",
                IbmMqObservabilityConstants.DESTINATION_KIND_TOPIC, "sub1",
                IbmMqEventObserver.Settlement.ON_DELIVERY));
        assertEquals(tags.get(IbmMqObservabilityConstants.TAG_SERVER_ADDRESS), "mq.example.com");
        assertEquals(tags.get(IbmMqObservabilityConstants.TAG_SERVER_PORT), "1414");
        assertEquals(tags.get(IbmMqObservabilityConstants.TAG_DESTINATION_NAME), "DEV.TOPIC.1");
        assertEquals(tags.get(IbmMqObservabilityConstants.TAG_DESTINATION_KIND),
                IbmMqObservabilityConstants.DESTINATION_KIND_TOPIC);
        assertEquals(tags.get(IbmMqObservabilityConstants.TAG_CONSUMER_GROUP), "sub1");
        assertEquals(tags.get(IbmMqObservabilityConstants.TAG_EVENT_TYPE), "message");
        // A connection has no destination or consumer group to tag
        Map<String, String> connectionTags = IbmMqTracingUtil.standardSpanTags(listener);
        assertFalse(connectionTags.containsKey(IbmMqObservabilityConstants.TAG_DESTINATION_NAME));
        assertFalse(connectionTags.containsKey(IbmMqObservabilityConstants.TAG_CONSUMER_GROUP));
        // No tag carries the credentials of the connection
        for (String value : tags.values()) {
            assertFalse(value.contains("password"));
        }
    }

    @Test
    public void testSpanContextOf() {
        Map<String, String> traceContext = Map.of("traceparent", TRACEPARENT);
        assertSame(IbmMqTracingUtil.spanContextOf(traceContext), traceContext);
        // A handler run whose span the runtime has not started yet
        assertTrue(IbmMqTracingUtil.spanContextOf(new ObserverContext()).isEmpty());
        assertTrue(IbmMqTracingUtil.spanContextOf(null).isEmpty());
        assertTrue(IbmMqTracingUtil.spanContextOf("not a span").isEmpty());
    }

    @Test
    public void testStrandProperties() {
        assertNull(IbmMqTracingUtil.strandProperties(null));
        ObserverContext context = new ObserverContext();
        assertSame(IbmMqTracingUtil.strandProperties(context).get(ObservabilityConstants.KEY_OBSERVER_CONTEXT),
                context);
    }

    @Test
    public void testNothingIsTracedWithObservabilityOff() {
        IbmMqEventObserver observer = IbmMqEventObserver.disabled();
        assertNull(IbmMqTracingUtil.createHandlerContext(observer, IbmMqObservabilityConstants.HANDLER_ON_MESSAGE,
                null));
        assertNull(IbmMqTracingUtil.startCall(null, observer));
        // With no span, every trace call is a no-op
        IbmMqTracingUtil.injectTraceContext(null, new MQMessage(), null);
        IbmMqTracingUtil.injectTraceContext(null, (Message) null);
        IbmMqTracingUtil.tracePublish(null, new MQMessage(), 1);
        IbmMqTracingUtil.tracePublish(null, (Message) null, 1);
        assertNull(IbmMqTracingUtil.traceGet(null, new MQMessage(), Map.of(), 1));
        IbmMqTracingUtil.traceAcknowledge(null, IbmMqPendingSettlements.Drained.EMPTY, null, false);
        IbmMqTracingUtil.traceTransaction(null, IbmMqPendingSettlements.Drained.EMPTY, true, false);
    }

    @Test
    public void testDeliveryObserverContextContinuesThePublisher() {
        Map<String, String> traceContext = Map.of("traceparent", TRACEPARENT);
        IbmMqDeliveryObserverContext context = new IbmMqDeliveryObserverContext(traceContext, new HashMap<>());
        assertEquals(context.getProperty(ObservabilityConstants.PROPERTY_TRACE_PROPERTIES), traceContext);
        IbmMqDeliveryObserverContext withoutPublisher = new IbmMqDeliveryObserverContext(Map.of(), new HashMap<>());
        assertNull(withoutPublisher.getProperty(ObservabilityConstants.PROPERTY_TRACE_PROPERTIES));
        // The runtime may set no span; nothing is tagged then
        withoutPublisher.setSpan(null);
    }

    @Test
    public void testSameSpan() {
        Map<String, String> context = Map.of("traceparent", TRACEPARENT);
        assertTrue(IbmMqSpanLink.sameSpan(context, Map.of("traceparent", TRACEPARENT)));
        assertFalse(IbmMqSpanLink.sameSpan(context, Map.of("traceparent", OTHER_TRACEPARENT)));
        assertFalse(IbmMqSpanLink.sameSpan(context, Map.of()));
        assertFalse(IbmMqSpanLink.sameSpan(null, context));
        assertFalse(IbmMqSpanLink.sameSpan(Map.of("traceparent", "malformed"), Map.of("traceparent", "malformed")));
        assertTrue(IbmMqSpanLink.isSupported());
    }

    @Test
    public void testPendingSettlementsCap() {
        IbmMqEventObserver observer = IbmMqEventObserver.disabled();
        IbmMqPendingSettlements pending = new IbmMqPendingSettlements(2);
        assertEquals(pending.add(observer, "first"), IbmMqPendingSettlements.Added.TRACKED);
        assertEquals(pending.add(observer, "second"), IbmMqPendingSettlements.Added.TRACKED);
        // Past the cap a message keeps no span source, but its settlement still counts
        assertEquals(pending.add(observer, "third"), IbmMqPendingSettlements.Added.UNTRACKED);
        assertEquals(pending.size(), 2);
        IbmMqPendingSettlements.Drained drained = pending.drain();
        assertEquals(drained.count(), 3);
        assertFalse(drained.complete());
        assertEquals(drained.entries().stream().map(IbmMqPendingSettlements.Entry::spanSource).toList(),
                List.of("first", "second"));
        assertEquals(pending.size(), 0);
        assertTrue(pending.drain().complete());
        pending.add(observer, "fourth");
        assertEquals(pending.close(IbmMqObservabilityConstants.OUTCOME_ACCEPTED, NONE).count(), 1);
        // After close a message is not kept, and takes the outcome the close applied
        assertEquals(pending.add(observer, "fifth"), IbmMqPendingSettlements.Added.CLOSED);
        assertEquals(pending.closedOutcome(), IbmMqObservabilityConstants.OUTCOME_ACCEPTED);
        assertEquals(pending.closedReason(), NONE);
        assertEquals(pending.drain().count(), 0);
    }

    @Test
    public void testPendingSettlementsReportEachObserver() {
        ObservabilityTestSupport.enableMetrics();
        try {
            IbmMqEventObserver listener = IbmMqEventObserver.connection(true,
                    IbmMqObservabilityConstants.TYPE_LISTENER, "localhost", 1414,
                    IbmMqEventObserver.Settlement.ON_DELIVERY);
            IbmMqEventObserver service = listener.forService("DEV.QUEUE.1",
                    IbmMqObservabilityConstants.DESTINATION_KIND_QUEUE, null,
                    IbmMqEventObserver.Settlement.TRANSACTED);
            IbmMqPendingSettlements pending = new IbmMqPendingSettlements(1);
            pending.add(service, null);
            pending.add(service, null);
            pending.drain().settle(IbmMqObservabilityConstants.OUTCOME_ACCEPTED, NONE);
            assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_ACCEPTED, NONE), 2);
        } finally {
            ObservabilityTestSupport.disableMetrics();
        }
    }

    @Test
    public void testMetricsAreNotRecordedWhenOff() {
        IbmMqEventObserverContext context = new IbmMqEventObserverContext(IbmMqObservabilityConstants.TYPE_CLIENT,
                null, null, null, null);
        IbmMqMetricsUtil.reportEventStage(context, IbmMqObservabilityConstants.STAGE_RECEIVED,
                IbmMqObservabilityConstants.OUTCOME_SUCCESS, null, null, 1);
        IbmMqMetricsUtil.reportBytesTransferred(context, IbmMqObservabilityConstants.DIRECTION_INBOUND, 1);
        IbmMqMetricsUtil.reportInternalOperationDuration(context, IbmMqObservabilityConstants.OPERATION_POLL, NONE,
                0.1);
        IbmMqMetricsUtil.reportLinksActive(context, 1);
        IbmMqMetricsUtil.reportInProgress(context, IbmMqObservabilityConstants.INPROGRESS_INFLIGHT, 1);
        assertFalse(IbmMqMetricsUtil.metricsEnabled());
    }

    @SuppressWarnings("unchecked")
    private static <T extends Message> T jmsMessage(Class<T> type, Map<String, Object> properties, String text) {
        return ObservabilityTestSupport.stub(type, (proxy, method, args) -> switch (method.getName()) {
            case "getObjectProperty" -> properties.get((String) args[0]);
            case "propertyExists" -> properties.containsKey((String) args[0]);
            case "getIntProperty" -> properties.get((String) args[0]);
            case "getJMSMessageID" -> "ID:414D5120514D31202020202020202020";
            case "getJMSCorrelationID" -> "order-7";
            case "getJMSTimestamp" -> 1_700_000_000_000L;
            case "getText" -> text;
            case "getBodyLength" -> 42L;
            case "getBody" -> "body";
            default -> ObservabilityTestSupport.defaultValue(method.getReturnType());
        });
    }
}
