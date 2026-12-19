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
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObservabilityConstants;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.tracer.BSpan;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.jms.Message;

import static io.ballerina.lib.ibm.ibmmq.observability.IbmMqObservabilityConstants.NONE;

/**
 * Distributed tracing of the IBM MQ connector: tags the runtime's spans of client calls and handler runs, carries
 * the W3C trace context in the message properties, and links spans to the messages they concern. Failures are
 * logged at debug level and never affect messaging.
 *
 * @since 1.5.0
 */
public final class IbmMqTracingUtil {

    private static final Logger LOGGER = Logger.getLogger(IbmMqTracingUtil.class.getName());

    private static final String TRACEPARENT = "traceparent";
    private static final List<String> TRACE_HEADERS = List.of(TRACEPARENT, "tracestate", "baggage");
    private static final String JMS_ID_PREFIX = "ID:";
    private static final String JMSX_DELIVERY_COUNT = "JMSXDeliveryCount";
    private static final BString PROPERTIES = StringUtils.fromString("properties");
    // A property with no folder prefix is in the usr folder, so the two names address one property
    private static final String USR_PREFIX = "usr.";
    // The runtime's tracing setting; unit tests turn tracing on without a Ballerina runtime
    private static volatile BooleanSupplier tracingEnabledCheck = ObserveUtils::isTracingEnabled;

    private IbmMqTracingUtil() {
    }

    static boolean tracingEnabled() {
        return tracingEnabledCheck.getAsBoolean();
    }

    static void setTracingEnabledCheck(BooleanSupplier check) {
        tracingEnabledCheck = check;
    }

    /**
     * Tags the client call running now and returns its observer context. Call it before the call yields, as the
     * context belongs to the calling strand.
     */
    public static ObserverContext startCall(Environment env, IbmMqEventObserver observer) {
        ObserverContext context = observer.tagRuntimeCall(env);
        BSpan span = spanOf(context);
        if (span != null) {
            try {
                span.addTags(standardSpanTags(observer));
            } catch (Throwable t) {
                LOGGER.log(Level.FINE, "Failed to tag an IBM MQ call", t);
            }
        }
        return context;
    }

    /**
     * Adds the trace context of a put to the message properties. A property the application set wins, under its
     * plain name or its {@code usr.} name, which IBM MQ treats as the same property.
     *
     * @param bMessage the Ballerina message the MQ message was built from, whose properties the application set
     */
    public static void injectTraceContext(ObserverContext context, MQMessage message, BMap<BString, Object> bMessage) {
        BSpan span = spanOf(context);
        if (span == null || message == null) {
            return;
        }
        try {
            Object userProperties = bMessage == null ? null : bMessage.get(PROPERTIES);
            for (Map.Entry<String, String> header : span.extractContextAsHttpHeaders().entrySet()) {
                if (userProperties instanceof BMap<?, ?> properties && setByApplication(properties, header.getKey())) {
                    continue;
                }
                message.setStringProperty(header.getKey(), header.getValue());
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to inject the trace context into an IBM MQ message", t);
        }
    }

    private static boolean setByApplication(BMap<?, ?> properties, String name) {
        return properties.containsKey(StringUtils.fromString(name))
                || properties.containsKey(StringUtils.fromString(USR_PREFIX + name));
    }

    /**
     * Adds the trace context of a JMS send to the message properties. A property the application set wins.
     */
    public static void injectTraceContext(ObserverContext context, Message message) {
        BSpan span = spanOf(context);
        if (span == null || message == null) {
            return;
        }
        try {
            for (Map.Entry<String, String> header : span.extractContextAsHttpHeaders().entrySet()) {
                if (!message.propertyExists(header.getKey())) {
                    message.setStringProperty(header.getKey(), header.getValue());
                }
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to inject the trace context into an IBM MQ JMS message", t);
        }
    }

    /**
     * Tags the span of a put with the message it put. Read after the put: the queue manager sets the message id and
     * the put time.
     */
    public static void tracePublish(ObserverContext context, MQMessage message, long size) {
        BSpan span = spanOf(context);
        if (span == null || message == null) {
            return;
        }
        try {
            Map<String, String> tags = new HashMap<>();
            tags.put(IbmMqObservabilityConstants.TAG_EVENT_SIZE, String.valueOf(size));
            putIfPresent(tags, IbmMqObservabilityConstants.TAG_EVENT_ID, hexId(message.messageId));
            putIfPresent(tags, IbmMqObservabilityConstants.TAG_EVENT_CORRELATION_ID, hexId(message.correlationId));
            if (message.putDateTime != null) {
                tags.put(IbmMqObservabilityConstants.TAG_EVENT_CREATED,
                        String.valueOf(message.putDateTime.getTimeInMillis()));
            }
            span.addTags(tags);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to trace an IBM MQ put", t);
        }
    }

    /**
     * Tags the span of a JMS send with the message it sent. Read after the send, which sets the message id.
     */
    public static void tracePublish(ObserverContext context, Message message, long size) {
        BSpan span = spanOf(context);
        if (span == null || message == null) {
            return;
        }
        try {
            Map<String, String> tags = jmsIdentityTags(message);
            tags.put(IbmMqObservabilityConstants.TAG_EVENT_SIZE, String.valueOf(size));
            span.addTags(tags);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to trace an IBM MQ send", t);
        }
    }

    /**
     * Tags the span of a get with the message it returned and links it to the span that put the message: the get
     * span has its own parent, the caller's code.
     *
     * @return the trace context of the get span, for the settlement to link to, or {@code null}
     */
    public static Map<String, String> traceGet(ObserverContext context, MQMessage message,
                                               Map<String, String> publishContext, long size) {
        BSpan span = spanOf(context);
        if (span == null || message == null) {
            return null;
        }
        try {
            Map<String, String> tags = new HashMap<>();
            tags.put(IbmMqObservabilityConstants.TAG_EVENT_SIZE, String.valueOf(size));
            String eventId = hexId(message.messageId);
            putIfPresent(tags, IbmMqObservabilityConstants.TAG_EVENT_ID, eventId);
            putIfPresent(tags, IbmMqObservabilityConstants.TAG_EVENT_CORRELATION_ID, hexId(message.correlationId));
            if (message.putDateTime != null) {
                tags.put(IbmMqObservabilityConstants.TAG_EVENT_CREATED,
                        String.valueOf(message.putDateTime.getTimeInMillis()));
            }
            tags.put(IbmMqObservabilityConstants.TAG_EVENT_REDELIVERY_COUNT,
                    String.valueOf(Math.max(0, message.backoutCount)));
            span.addTags(tags);
            if (publishContext != null && !publishContext.isEmpty()) {
                new IbmMqSpanLink(publishContext, linkAttributes(eventId)).addTo(span);
            }
            return span.extractContextAsHttpHeaders();
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to trace an IBM MQ get", t);
            return null;
        }
    }

    /**
     * Creates the observer context of a listener handler run, for the strand properties under
     * {@link ObservabilityConstants#KEY_OBSERVER_CONTEXT}. With tracing on, the runtime starts the handler span from
     * it as a child of the span that put the message; with only metrics on, it tags the runtime's handler metrics.
     *
     * @param message the message the handler gets, or {@code null} for {@code onError}
     * @return the context, or {@code null} when observability is off
     */
    public static ObserverContext createHandlerContext(IbmMqEventObserver observer, String handlerName,
                                                       Message message) {
        return createHandlerContext(observer, handlerName, message, -1);
    }

    /**
     * Creates the observer context of a listener handler run, with the payload size the caller already computed.
     *
     * @param payloadSize the message's payload size, see {@link #payloadSize(Message)}, or a negative value to have
     *                    it computed here
     */
    public static ObserverContext createHandlerContext(IbmMqEventObserver observer, String handlerName,
                                                       Message message, long payloadSize) {
        if (!ObserveUtils.isObservabilityEnabled()) {
            return null;
        }
        try {
            ObserverContext context;
            if (ObserveUtils.isTracingEnabled()) {
                Map<String, String> spanTags = standardSpanTags(observer);
                spanTags.put(IbmMqObservabilityConstants.TAG_HANDLER_NAME, handlerName);
                Map<String, String> traceContext = Map.of();
                if (message != null) {
                    spanTags.putAll(deliveryTags(message, payloadSize));
                    traceContext = traceHeadersOf(message);
                }
                context = new IbmMqDeliveryObserverContext(traceContext, spanTags);
            } else {
                // No tracing observer runs, so a context without a span only tags the runtime's handler metrics
                context = new ObserverContext();
            }
            observer.tagRuntimeContext(context);
            return context;
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to create the observer context of an IBM MQ handler", t);
            return null;
        }
    }

    /**
     * The strand properties that hand a handler run's observer context to the runtime, or {@code null}.
     */
    public static Map<String, Object> strandProperties(ObserverContext observerContext) {
        if (observerContext == null) {
            return null;
        }
        Map<String, Object> properties = new HashMap<>();
        properties.put(ObservabilityConstants.KEY_OBSERVER_CONTEXT, observerContext);
        return properties;
    }

    /**
     * Tags the span of a {@code caller->acknowledge()} and links it to the handler run of every message it
     * acknowledged and to the span that put the message given to it, unless one of them is already its parent. An
     * acknowledge that settles nothing, such as a repeated one, is not tagged, as no message was settled.
     *
     * @param message the JMS message given to {@code acknowledge}, or {@code null}
     */
    public static void traceAcknowledge(ObserverContext context, IbmMqPendingSettlements.Drained drained,
                                        Message message, boolean failed) {
        BSpan span = spanOf(context);
        if (span == null || drained == null || drained.count() == 0) {
            return;
        }
        try {
            Map<String, String> tags = new HashMap<>();
            tags.put(IbmMqObservabilityConstants.TAG_EVENT_STAGE, IbmMqObservabilityConstants.STAGE_SETTLED);
            tags.put(IbmMqObservabilityConstants.TAG_EVENT_OUTCOME, failed
                    ? IbmMqObservabilityConstants.OUTCOME_RELEASED : IbmMqObservabilityConstants.OUTCOME_ACCEPTED);
            if (failed) {
                tags.put(IbmMqObservabilityConstants.TAG_EVENT_OUTCOME_REASON,
                        IbmMqObservabilityConstants.REASON_ACK_FAILED);
            }
            String eventId = null;
            if (message != null) {
                eventId = jmsId(message.getJMSMessageID());
                putIfPresent(tags, IbmMqObservabilityConstants.TAG_EVENT_ID, eventId);
            }
            if (drained.count() > 1 && drained.complete()) {
                tags.put(IbmMqObservabilityConstants.TAG_EVENT_BATCH_SIZE, String.valueOf(drained.count()));
            }
            span.addTags(tags);
            Map<String, String> parentContext = traceContextOfParent(context);
            if (message != null) {
                Map<String, String> publishContext = traceHeadersOf(message);
                if (!publishContext.isEmpty() && !IbmMqSpanLink.sameSpan(publishContext, parentContext)) {
                    new IbmMqSpanLink(publishContext, linkAttributes(eventId)).addTo(span);
                }
            }
            linkSpanSources(span, drained, parentContext);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to trace an IBM MQ acknowledgement", t);
        }
    }

    /**
     * Tags the span of a {@code caller->commit()} or {@code rollback()} with its outcome and the number of messages
     * it ended, and links it to the handler run of each of them, unless that is already its parent.
     */
    public static void traceTransaction(ObserverContext context, IbmMqPendingSettlements.Drained drained,
                                        boolean commit, boolean failed) {
        BSpan span = spanOf(context);
        if (span == null || drained == null) {
            return;
        }
        try {
            Map<String, String> tags = new HashMap<>();
            tags.put(IbmMqObservabilityConstants.TAG_EVENT_STAGE, IbmMqObservabilityConstants.STAGE_SETTLED);
            tags.put(IbmMqObservabilityConstants.TAG_EVENT_OUTCOME, commit && !failed
                    ? IbmMqObservabilityConstants.OUTCOME_COMMITTED : IbmMqObservabilityConstants.OUTCOME_ROLLED_BACK);
            if (commit && failed) {
                tags.put(IbmMqObservabilityConstants.TAG_EVENT_OUTCOME_REASON,
                        IbmMqObservabilityConstants.REASON_COMMIT_FAILED);
            }
            if (drained.complete()) {
                tags.put(IbmMqObservabilityConstants.TAG_EVENT_BATCH_SIZE, String.valueOf(drained.count()));
            }
            span.addTags(tags);
            linkSpanSources(span, drained, traceContextOfParent(context));
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to trace an IBM MQ transaction", t);
        }
    }

    private static void linkSpanSources(BSpan span, IbmMqPendingSettlements.Drained drained,
                                        Map<String, String> parentContext) {
        int links = 0;
        for (IbmMqPendingSettlements.Entry entry : drained.entries()) {
            if (links >= IbmMqObservabilityConstants.MAX_SPAN_LINKS) {
                return;
            }
            Map<String, String> sourceContext = spanContextOf(entry.spanSource());
            if (!sourceContext.isEmpty() && !IbmMqSpanLink.sameSpan(sourceContext, parentContext)) {
                new IbmMqSpanLink(sourceContext, Map.of()).addTo(span);
                links++;
            }
        }
    }

    static Map<String, String> standardSpanTags(IbmMqEventObserver observer) {
        Map<String, String> tags = new HashMap<>();
        tags.put(IbmMqObservabilityConstants.TAG_SERVER_ADDRESS, observer.getServerAddress());
        tags.put(IbmMqObservabilityConstants.TAG_SERVER_PORT, observer.getServerPort());
        if (!NONE.equals(observer.getDestinationName())) {
            tags.put(IbmMqObservabilityConstants.TAG_DESTINATION_NAME, observer.getDestinationName());
            tags.put(IbmMqObservabilityConstants.TAG_DESTINATION_KIND, observer.getDestinationKind());
        }
        if (!NONE.equals(observer.getConsumerGroup())) {
            tags.put(IbmMqObservabilityConstants.TAG_CONSUMER_GROUP, observer.getConsumerGroup());
        }
        tags.put(IbmMqObservabilityConstants.TAG_EVENT_TYPE, IbmMqObservabilityConstants.EVENT_TYPE_MESSAGE);
        return tags;
    }

    static Map<String, String> deliveryTags(Message message) {
        return deliveryTags(message, -1);
    }

    // A negative payload size is computed here; the dispatcher passes the size it already read for the metrics
    static Map<String, String> deliveryTags(Message message, long payloadSize) {
        Map<String, String> tags = jmsIdentityTags(message);
        tags.put(IbmMqObservabilityConstants.TAG_EVENT_SIZE,
                String.valueOf(payloadSize >= 0 ? payloadSize : payloadSize(message)));
        try {
            if (message.propertyExists(JMSX_DELIVERY_COUNT)) {
                // JMS counts the first delivery, so a message delivered once has been redelivered zero times
                int deliveryCount = message.getIntProperty(JMSX_DELIVERY_COUNT);
                tags.put(IbmMqObservabilityConstants.TAG_EVENT_REDELIVERY_COUNT,
                        String.valueOf(Math.max(0, deliveryCount - 1)));
            }
        } catch (Throwable t) {
            // No delivery count on this message
        }
        return tags;
    }

    private static Map<String, String> jmsIdentityTags(Message message) {
        Map<String, String> tags = new HashMap<>();
        try {
            putIfPresent(tags, IbmMqObservabilityConstants.TAG_EVENT_ID, jmsId(message.getJMSMessageID()));
            putIfPresent(tags, IbmMqObservabilityConstants.TAG_EVENT_CORRELATION_ID,
                    jmsId(message.getJMSCorrelationID()));
            long timestamp = message.getJMSTimestamp();
            if (timestamp > 0) {
                tags.put(IbmMqObservabilityConstants.TAG_EVENT_CREATED, String.valueOf(timestamp));
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to read the identity of an IBM MQ JMS message", t);
        }
        return tags;
    }

    /**
     * The payload size of a JMS message: the UTF-8 bytes of a text message's text, the body length otherwise, the
     * same size the connector gives the application.
     */
    public static long payloadSize(Message message) {
        if (message == null) {
            return 0;
        }
        try {
            if (message instanceof javax.jms.TextMessage textMessage) {
                String text = textMessage.getText();
                return text == null ? 0 : text.getBytes(StandardCharsets.UTF_8).length;
            }
            if (message instanceof javax.jms.BytesMessage bytesMessage) {
                return bytesMessage.getBodyLength();
            }
            String body = message.getBody(String.class);
            return body == null ? 0 : body.getBytes(StandardCharsets.UTF_8).length;
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * Returns the W3C trace context carried in an MQ message's properties, or an empty map when it has no
     * {@code traceparent}.
     */
    public static Map<String, String> traceHeadersOf(MQMessage message) {
        // Reading the properties is skipped when nothing would use the context
        return tracingEnabled() ? readTraceHeaders(message) : new HashMap<>();
    }

    static Map<String, String> readTraceHeaders(MQMessage message) {
        Map<String, String> traceHeaders = new HashMap<>();
        if (message == null) {
            return traceHeaders;
        }
        String traceParent = stringProperty(message, TRACEPARENT);
        if (traceParent == null) {
            return traceHeaders;
        }
        traceHeaders.put(TRACEPARENT, traceParent);
        for (String key : TRACE_HEADERS.subList(1, TRACE_HEADERS.size())) {
            String value = stringProperty(message, key);
            if (value != null) {
                traceHeaders.put(key, value);
            }
        }
        return traceHeaders;
    }

    private static String stringProperty(MQMessage message, String name) {
        try {
            Object value = message.getObjectProperty(name);
            if (value == null) {
                return null;
            }
            return value instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : value.toString();
        } catch (Throwable t) {
            // The message has no such property
            return null;
        }
    }

    /**
     * Returns the W3C trace context carried in a JMS message's properties, or an empty map when it has no
     * {@code traceparent}.
     */
    static Map<String, String> traceHeadersOf(Message message) {
        Map<String, String> traceHeaders = new HashMap<>();
        if (message == null) {
            return traceHeaders;
        }
        try {
            if (message.getObjectProperty(TRACEPARENT) == null) {
                return traceHeaders;
            }
            for (String key : TRACE_HEADERS) {
                Object value = message.getObjectProperty(key);
                if (value != null) {
                    traceHeaders.put(key, value instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8)
                            : value.toString());
                }
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to read the trace context of an IBM MQ JMS message", t);
        }
        return traceHeaders;
    }

    /**
     * The lower-case hex of an MQ message or correlation id, or {@code null} when it is unset (all zeros).
     */
    static String hexId(byte[] id) {
        if (id == null) {
            return null;
        }
        for (byte b : id) {
            if (b != 0) {
                return HexFormat.of().formatHex(id);
            }
        }
        return null;
    }

    /**
     * A JMS message or correlation id as a tag. A provider id ({@code ID:} and the hex of the MQ id) loses its
     * prefix and reads like the MQ message id it carries, or is {@code null} when unset (all zeros). An id the
     * application set is kept as it is.
     */
    static String jmsId(String id) {
        if (id == null || id.isEmpty()) {
            return null;
        }
        if (!id.startsWith(JMS_ID_PREFIX)) {
            return id;
        }
        String value = id.substring(JMS_ID_PREFIX.length());
        if (value.isEmpty() || value.chars().allMatch(c -> c == '0')) {
            return null;
        }
        return value.toLowerCase(java.util.Locale.ROOT);
    }

    private static Map<String, String> linkAttributes(String eventId) {
        Map<String, String> attributes = new HashMap<>();
        putIfPresent(attributes, IbmMqObservabilityConstants.TAG_EVENT_ID, eventId);
        return attributes;
    }

    private static void putIfPresent(Map<String, String> tags, String key, String value) {
        if (value != null && !value.isEmpty()) {
            tags.put(key, value);
        }
    }

    /**
     * Returns the trace context of a span source: a trace context map, or the observer context of a handler run,
     * whose span exists once the runtime starts it. Empty when there is no span.
     */
    @SuppressWarnings("unchecked")
    static Map<String, String> spanContextOf(Object source) {
        if (source instanceof ObserverContext handlerContext) {
            BSpan span = handlerContext.getSpan();
            return span == null ? Map.of() : span.extractContextAsHttpHeaders();
        }
        return source instanceof Map<?, ?> context ? (Map<String, String>) context : Map.of();
    }

    private static Map<String, String> traceContextOfParent(ObserverContext context) {
        BSpan parentSpan = spanOf(context.getParent());
        return parentSpan == null ? Map.of() : parentSpan.extractContextAsHttpHeaders();
    }

    // Null when tracing is off or the call is not observed. A new context is never created: one without a span
    // becomes the parent of the next observed call on the strand, which then fails to start.
    private static BSpan spanOf(ObserverContext context) {
        return context == null || !tracingEnabled() ? null : context.getSpan();
    }
}
