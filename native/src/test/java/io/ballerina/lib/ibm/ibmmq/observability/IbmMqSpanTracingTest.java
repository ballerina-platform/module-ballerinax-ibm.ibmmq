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
import io.ballerina.runtime.api.creators.ValueCreator;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.tracer.BSpan;
import io.ballerina.runtime.observability.tracer.TracersStore;
import io.ballerina.runtime.observability.tracer.spi.TracerProvider;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.jms.Message;

import static io.ballerina.lib.ibm.ibmmq.observability.IbmMqObservabilityConstants.NONE;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * Tests the tracing of the connector with real spans: trace context injection, the links of gets and settlements,
 * the link cap and the tags of settlement spans. Spans are recorded by an OpenTelemetry SDK tracer.
 */
public class IbmMqSpanTracingTest {

    private static final String USER_TRACEPARENT = "00-11111111111111111111111111111111-2222222222222222-01";

    private final InMemorySpanExporter exporter = InMemorySpanExporter.create();
    private SdkTracerProvider tracerProvider;

    @BeforeClass
    public void enableTracing() {
        tracerProvider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
        TracersStore.getInstance().setTracerGenerator(new TracerProvider() {
            @Override
            public String getName() {
                return "test";
            }

            @Override
            public void init() {
            }

            @Override
            public Tracer getTracer(String serviceName) {
                return tracerProvider.get(serviceName);
            }

            @Override
            public ContextPropagators getPropagators() {
                return ContextPropagators.create(W3CTraceContextPropagator.getInstance());
            }
        });
        IbmMqTracingUtil.setTracingEnabledCheck(() -> true);
    }

    @AfterClass
    public void disableTracing() {
        IbmMqTracingUtil.setTracingEnabledCheck(ObserveUtils::isTracingEnabled);
        TracersStore.getInstance().setTracerGenerator(null);
        tracerProvider.close();
    }

    @BeforeMethod
    public void reset() {
        exporter.reset();
    }

    private static ObserverContext call(String operation) {
        ObserverContext context = new ObserverContext();
        context.setSpan(BSpan.start("ibm.ibmmq-test", operation, true));
        return context;
    }

    private SpanData finished(ObserverContext context) {
        context.getSpan().finishSpan();
        String spanId = context.getSpan().extractContextAsHttpHeaders().get("traceparent").split("-")[2];
        return exporter.getFinishedSpanItems().stream()
                .filter(span -> span.getSpanId().equals(spanId)).findFirst().orElseThrow();
    }

    private static String spanIdOf(Map<String, String> traceContext) {
        return traceContext.get("traceparent").split("-")[2];
    }

    private static String attribute(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }

    @Test
    public void testPutCarriesTheTraceContext() {
        ObserverContext put = call("put");
        MQMessage message = new MQMessage();
        IbmMqTracingUtil.injectTraceContext(put, message, ValueCreator.createMapValue());
        Map<String, String> carried = IbmMqTracingUtil.readTraceHeaders(message);
        assertEquals(carried.get("traceparent"), put.getSpan().extractContextAsHttpHeaders().get("traceparent"));
        assertEquals(IbmMqTracingUtil.traceHeadersOf(message), carried);
    }

    @Test
    public void testPropertyTheApplicationSetWins() {
        ObserverContext put = call("put");
        MQMessage message = new MQMessage();
        BMap<BString, Object> properties = ValueCreator.createMapValue();
        properties.put(StringUtils.fromString("traceparent"), ValueCreator.createMapValue());
        BMap<BString, Object> bMessage = ValueCreator.createMapValue();
        bMessage.put(StringUtils.fromString("properties"), properties);
        IbmMqTracingUtil.injectTraceContext(put, message, bMessage);
        // The connector did not write the application's property
        assertTrue(IbmMqTracingUtil.readTraceHeaders(message).isEmpty());
    }

    @Test
    public void testPropertyTheApplicationSetInTheUsrFolderWins() throws Exception {
        ObserverContext put = call("put");
        MQMessage message = new MQMessage();
        BMap<BString, Object> properties = ValueCreator.createMapValue();
        properties.put(StringUtils.fromString("usr.traceparent"), ValueCreator.createMapValue());
        BMap<BString, Object> bMessage = ValueCreator.createMapValue();
        bMessage.put(StringUtils.fromString("properties"), properties);
        IbmMqTracingUtil.injectTraceContext(put, message, bMessage);
        // usr.traceparent and traceparent name one property, which the application set
        assertTrue(IbmMqTracingUtil.readTraceHeaders(message).isEmpty());
    }

    @Test
    public void testJmsSendCarriesTheTraceContext() {
        ObserverContext send = call("send");
        Map<String, Object> properties = new HashMap<>();
        Message message = jmsMessage(properties);
        IbmMqTracingUtil.injectTraceContext(send, message);
        assertEquals(properties.get("traceparent"), send.getSpan().extractContextAsHttpHeaders().get("traceparent"));

        Map<String, Object> userProperties = new HashMap<>();
        userProperties.put("traceparent", USER_TRACEPARENT);
        IbmMqTracingUtil.injectTraceContext(send, jmsMessage(userProperties));
        assertEquals(userProperties.get("traceparent"), USER_TRACEPARENT);

        IbmMqTracingUtil.tracePublish(send, message, 5);
        SpanData span = finished(send);
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_SIZE), "5");
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_ID), "414d5120");
    }

    @Test
    public void testPutTags() throws Exception {
        ObserverContext put = call("put");
        MQMessage message = new MQMessage();
        message.messageId = new byte[]{0x41, 0x4d, 0x51, 0x20};
        message.putDateTime = new java.util.GregorianCalendar();
        IbmMqTracingUtil.tracePublish(put, message, 7);
        SpanData span = finished(put);
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_ID), "414d5120");
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_SIZE), "7");
        assertNotNull(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_CREATED));
        assertNull(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_CORRELATION_ID));
    }

    @Test
    public void testGetLinksToThePut() {
        ObserverContext put = call("put");
        Map<String, String> publishContext = put.getSpan().extractContextAsHttpHeaders();
        ObserverContext get = call("get");
        MQMessage message = new MQMessage();
        message.messageId = new byte[]{0x01, 0x02};
        message.backoutCount = 2;
        Map<String, String> getContext = IbmMqTracingUtil.traceGet(get, message, publishContext, 9);
        assertEquals(getContext, get.getSpan().extractContextAsHttpHeaders());
        SpanData span = finished(get);
        assertEquals(span.getLinks().size(), 1);
        assertEquals(span.getLinks().get(0).getSpanContext().getSpanId(), spanIdOf(publishContext));
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_REDELIVERY_COUNT), "2");
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_ID), "0102");
        // A message put without tracing has nothing to link to
        ObserverContext untraced = call("get");
        IbmMqTracingUtil.traceGet(untraced, new MQMessage(), Map.of(), 1);
        assertTrue(finished(untraced).getLinks().isEmpty());
    }

    @Test
    public void testAcknowledgeLinksToEveryHandlerItSettles() {
        ObserverContext handler = call("onMessage");
        ObserverContext otherHandler = call("onMessage");
        IbmMqPendingSettlements pending = new IbmMqPendingSettlements();
        pending.add(IbmMqEventObserver.disabled(), handler);
        pending.add(IbmMqEventObserver.disabled(), otherHandler);
        ObserverContext acknowledge = call("acknowledge");
        Map<String, Object> properties = new HashMap<>();
        properties.put("traceparent", USER_TRACEPARENT);
        IbmMqTracingUtil.traceAcknowledge(acknowledge, pending.drain(), jmsMessage(properties), false);
        SpanData span = finished(acknowledge);
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_STAGE),
                IbmMqObservabilityConstants.STAGE_SETTLED);
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_OUTCOME),
                IbmMqObservabilityConstants.OUTCOME_ACCEPTED);
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_BATCH_SIZE), "2");
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_ID), "414d5120");
        // The put of the acknowledged message and both handler runs
        List<String> linked = span.getLinks().stream().map(link -> link.getSpanContext().getSpanId()).toList();
        assertEquals(linked, List.of("2222222222222222",
                spanIdOf(handler.getSpan().extractContextAsHttpHeaders()),
                spanIdOf(otherHandler.getSpan().extractContextAsHttpHeaders())));
    }

    @Test
    public void testFailedAcknowledge() {
        IbmMqPendingSettlements pending = new IbmMqPendingSettlements();
        pending.add(IbmMqEventObserver.disabled(), null);
        ObserverContext acknowledge = call("acknowledge");
        IbmMqTracingUtil.traceAcknowledge(acknowledge, pending.drain(), null, true);
        SpanData span = finished(acknowledge);
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_OUTCOME),
                IbmMqObservabilityConstants.OUTCOME_RELEASED);
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_OUTCOME_REASON),
                IbmMqObservabilityConstants.REASON_ACK_FAILED);
        // One message is not a batch
        assertNull(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_BATCH_SIZE));
        // An acknowledge that settles nothing is not tagged
        ObserverContext ignored = call("acknowledge");
        IbmMqTracingUtil.traceAcknowledge(ignored, null, null, false);
        assertNull(attribute(finished(ignored), IbmMqObservabilityConstants.TAG_EVENT_STAGE));
        // Nor is a repeated acknowledge, which finds nothing left to settle
        ObserverContext repeated = call("acknowledge");
        IbmMqTracingUtil.traceAcknowledge(repeated, IbmMqPendingSettlements.Drained.EMPTY, null, false);
        SpanData repeatedSpan = finished(repeated);
        assertNull(attribute(repeatedSpan, IbmMqObservabilityConstants.TAG_EVENT_STAGE));
        assertNull(attribute(repeatedSpan, IbmMqObservabilityConstants.TAG_EVENT_OUTCOME));
    }

    @Test
    public void testCommitLinksAreCapped() {
        IbmMqPendingSettlements pending = new IbmMqPendingSettlements();
        for (int i = 0; i < 200; i++) {
            pending.add(IbmMqEventObserver.disabled(), call("onMessage").getSpan().extractContextAsHttpHeaders());
        }
        ObserverContext commit = call("commit");
        IbmMqTracingUtil.traceTransaction(commit, pending.drain(), true, false);
        SpanData span = finished(commit);
        assertEquals(span.getLinks().size(), IbmMqObservabilityConstants.MAX_SPAN_LINKS);
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_OUTCOME),
                IbmMqObservabilityConstants.OUTCOME_COMMITTED);
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_BATCH_SIZE), "200");
    }

    @Test
    public void testTransactionOutcomes() {
        ObserverContext rollback = call("rollback");
        IbmMqTracingUtil.traceTransaction(rollback, IbmMqPendingSettlements.Drained.EMPTY, false, false);
        assertEquals(attribute(finished(rollback), IbmMqObservabilityConstants.TAG_EVENT_OUTCOME),
                IbmMqObservabilityConstants.OUTCOME_ROLLED_BACK);

        IbmMqPendingSettlements pending = new IbmMqPendingSettlements(0);
        pending.add(IbmMqEventObserver.disabled(), null);
        ObserverContext failedCommit = call("commit");
        IbmMqTracingUtil.traceTransaction(failedCommit, pending.drain(), true, true);
        SpanData span = finished(failedCommit);
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_OUTCOME),
                IbmMqObservabilityConstants.OUTCOME_ROLLED_BACK);
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_OUTCOME_REASON),
                IbmMqObservabilityConstants.REASON_COMMIT_FAILED);
        // A message past the tracking cap makes the count unreliable
        assertNull(attribute(span, IbmMqObservabilityConstants.TAG_EVENT_BATCH_SIZE));
    }

    @Test
    public void testSettlementDoesNotLinkToItsParent() {
        ObserverContext handler = call("onMessage");
        ObserverContext commit = new ObserverContext();
        commit.setParent(handler);
        commit.setSpan(BSpan.start(handler.getSpan(), "ibm.ibmmq-test", "commit", true));
        IbmMqPendingSettlements pending = new IbmMqPendingSettlements();
        pending.add(IbmMqEventObserver.disabled(), handler);
        IbmMqTracingUtil.traceTransaction(commit, pending.drain(), true, false);
        SpanData span = finished(commit);
        assertTrue(span.getLinks().isEmpty(), "the commit links to the handler that is its parent");
        assertEquals(span.getParentSpanId(), spanIdOf(handler.getSpan().extractContextAsHttpHeaders()));
    }

    @Test
    public void testStartCallTagsTheSpan() {
        ObserverContext context = call("put");
        IbmMqEventObserver observer = IbmMqEventObserver.connection(false, IbmMqObservabilityConstants.TYPE_CLIENT,
                "localhost", 1414, IbmMqEventObserver.Settlement.UNIT_OF_WORK)
                .forDestination("DEV.QUEUE.1", IbmMqObservabilityConstants.DESTINATION_KIND_QUEUE);
        context.getSpan().addTags(IbmMqTracingUtil.standardSpanTags(observer));
        SpanData span = finished(context);
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_DESTINATION_NAME), "DEV.QUEUE.1");
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_SERVER_ADDRESS), "localhost");
        assertFalse(span.getAttributes().asMap().containsKey(
                AttributeKey.stringKey(IbmMqObservabilityConstants.TAG_CONSUMER_GROUP)));
        assertEquals(NONE, observer.getConsumerGroup());
    }

    @Test
    public void testHandlerSpanIsTaggedWhenStarted() {
        Map<String, String> tags = new HashMap<>();
        tags.put(IbmMqObservabilityConstants.TAG_HANDLER_NAME, IbmMqObservabilityConstants.HANDLER_ON_MESSAGE);
        IbmMqDeliveryObserverContext context = new IbmMqDeliveryObserverContext(Map.of(), tags);
        context.setSpan(BSpan.start("ibm.ibmmq-test", "onMessage", false));
        SpanData span = finished(context);
        assertEquals(attribute(span, IbmMqObservabilityConstants.TAG_HANDLER_NAME),
                IbmMqObservabilityConstants.HANDLER_ON_MESSAGE);
    }

    @Test
    public void testSpanLinkAttributes() {
        ObserverContext context = call("get");
        new IbmMqSpanLink(Map.of("traceparent", USER_TRACEPARENT),
                Map.of(IbmMqObservabilityConstants.TAG_EVENT_ID, "0102")).addTo(context.getSpan());
        List<LinkData> links = new ArrayList<>(finished(context).getLinks());
        assertEquals(links.size(), 1);
        assertEquals(links.get(0).getAttributes().get(AttributeKey.stringKey(IbmMqObservabilityConstants.TAG_EVENT_ID)),
                "0102");
        assertTrue(IbmMqSpanLink.isSupported());
    }

    private static Message jmsMessage(Map<String, Object> properties) {
        return ObservabilityTestSupport.stub(Message.class, (proxy, method, args) -> switch (method.getName()) {
            case "getObjectProperty" -> properties.get((String) args[0]);
            case "propertyExists" -> properties.containsKey((String) args[0]);
            case "setStringProperty" -> {
                properties.put((String) args[0], args[1]);
                yield null;
            }
            case "getJMSMessageID" -> "ID:414D5120";
            default -> ObservabilityTestSupport.defaultValue(method.getReturnType());
        });
    }
}
