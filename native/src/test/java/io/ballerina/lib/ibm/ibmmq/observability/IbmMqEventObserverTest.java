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

import com.ibm.mq.MQException;
import com.ibm.mq.constants.CMQC;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.metrics.Tag;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import javax.jms.JMSException;

import static io.ballerina.lib.ibm.ibmmq.observability.IbmMqObservabilityConstants.NONE;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotSame;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

/**
 * Tests the {@code event_*} bookkeeping: server parsing, destination templates, link judgement, and the in-flight
 * and settlement counts of every settlement mode, recorded into an in-memory metric registry.
 */
public class IbmMqEventObserverTest {

    private static final String QUEUE = "DEV.QUEUE.1";

    @BeforeMethod
    public void enableMetrics() {
        ObservabilityTestSupport.enableMetrics();
    }

    @AfterMethod
    public void disableMetrics() {
        ObservabilityTestSupport.disableMetrics();
    }

    private static IbmMqEventObserver queueManager() {
        return IbmMqEventObserver.connection(true, IbmMqObservabilityConstants.TYPE_CLIENT, "MQ.Example.com", 1414,
                IbmMqEventObserver.Settlement.UNIT_OF_WORK);
    }

    private static IbmMqEventObserver listener() {
        return IbmMqEventObserver.connection(true, IbmMqObservabilityConstants.TYPE_LISTENER, "localhost", 1414,
                IbmMqEventObserver.Settlement.ON_DELIVERY);
    }

    private static IbmMqEventObserver service(IbmMqEventObserver.Settlement settlement) {
        return listener().forService(QUEUE, IbmMqObservabilityConstants.DESTINATION_KIND_QUEUE, null, settlement);
    }

    @Test
    public void testParseServer() {
        assertServer("MQ.Example.com", 1414, "mq.example.com", "1414");
        assertServer("localhost", 1415, "localhost", "1415");
        assertServer("localhost", 0, "localhost", "1414");
        assertServer("host1(1416),host2(1417)", 1414, "host1", "1416");
        assertServer("host1(),host2", 1418, "host1", "1418");
        assertServer("[::1]", 1414, "::1", "1414");
        assertServer("tcp://user@broker", 1414, "broker", "1414");
        assertServer(null, 1414, NONE, NONE);
        assertServer("  ", 1414, NONE, NONE);
        assertServer("()", 1414, NONE, NONE);
    }

    private static void assertServer(String host, long port, String address, String serverPort) {
        String[] server = IbmMqEventObserver.parseServer(host, port);
        assertEquals(server[0], address);
        assertEquals(server[1], serverPort);
    }

    @Test
    public void testDestinationTemplate() {
        assertEquals(IbmMqEventObserver.destinationTemplate("DEV.QUEUE.1"), "DEV.QUEUE.1");
        assertEquals(IbmMqEventObserver.destinationTemplate(" DEV.QUEUE.1 "), "DEV.QUEUE.1");
        assertEquals(IbmMqEventObserver.destinationTemplate("AMQ.5F1E2D3C21A40002"), "AMQ.*");
        assertEquals(IbmMqEventObserver.destinationTemplate("queue:///AMQ.5F1E2D3C21A40002?persistence=1"),
                "AMQ.*");
        assertEquals(IbmMqEventObserver.destinationTemplate("queue:///DEV.QUEUE.2"), "DEV.QUEUE.2");
        assertEquals(IbmMqEventObserver.destinationTemplate(null), NONE);
        assertEquals(IbmMqEventObserver.destinationTemplate(""), NONE);
    }

    @Test
    public void testQueueManagerUnreachable() {
        assertTrue(IbmMqEventObserver.isQueueManagerUnreachable(mqException(CMQC.MQRC_CONNECTION_BROKEN)));
        assertTrue(IbmMqEventObserver.isQueueManagerUnreachable(mqException(CMQC.MQRC_Q_MGR_NOT_AVAILABLE)));
        assertTrue(IbmMqEventObserver.isQueueManagerUnreachable(
                new RuntimeException(mqException(CMQC.MQRC_HOST_NOT_AVAILABLE))));
        JMSException jmsException = new JMSException("JMSWMQ2002");
        jmsException.setLinkedException(mqException(CMQC.MQRC_CONNECTION_BROKEN));
        assertTrue(IbmMqEventObserver.isQueueManagerUnreachable(jmsException));
        // The queue manager answered: the link is up
        assertFalse(IbmMqEventObserver.isQueueManagerUnreachable(mqException(CMQC.MQRC_UNKNOWN_OBJECT_NAME)));
        assertFalse(IbmMqEventObserver.isQueueManagerUnreachable(new JMSException("no linked exception")));
        assertFalse(IbmMqEventObserver.isQueueManagerUnreachable(null));
    }

    private static MQException mqException(int reason) {
        return new MQException(CMQC.MQCC_FAILED, reason, "test");
    }

    @Test
    public void testErrorType() {
        assertEquals(IbmMqEventObserver.errorType(null), NONE);
        assertEquals(IbmMqEventObserver.errorType(mqException(CMQC.MQRC_CONNECTION_BROKEN)), "MQException");
        assertEquals(IbmMqEventObserver.errorType(new RuntimeException() { }), IbmMqObservabilityConstants.OTHER_ERROR);
    }

    @Test
    public void testGetOptions() {
        assertTrue(IbmMqEventObserver.isBrowse(CMQC.MQGMO_BROWSE_FIRST));
        assertTrue(IbmMqEventObserver.isBrowse(CMQC.MQGMO_BROWSE_NEXT | CMQC.MQGMO_WAIT));
        assertFalse(IbmMqEventObserver.isBrowse(CMQC.MQGMO_MSG_UNDER_CURSOR));
        assertFalse(IbmMqEventObserver.isBrowse(CMQC.MQGMO_NO_WAIT));
        assertTrue(IbmMqEventObserver.isSyncpoint(CMQC.MQGMO_SYNCPOINT, CMQC.MQPER_NOT_PERSISTENT));
        assertTrue(IbmMqEventObserver.isSyncpoint(CMQC.MQGMO_SYNCPOINT_IF_PERSISTENT, CMQC.MQPER_PERSISTENT));
        assertFalse(IbmMqEventObserver.isSyncpoint(CMQC.MQGMO_SYNCPOINT_IF_PERSISTENT, CMQC.MQPER_NOT_PERSISTENT));
        assertFalse(IbmMqEventObserver.isSyncpoint(CMQC.MQGMO_NO_SYNCPOINT, CMQC.MQPER_PERSISTENT));
    }

    @Test
    public void testPublished() {
        IbmMqEventObserver queue = queueManager().forDestination(QUEUE,
                IbmMqObservabilityConstants.DESTINATION_KIND_QUEUE);
        queue.published(true, 11);
        queue.published(false, 0);
        assertEquals(ObservabilityTestSupport.stage(IbmMqObservabilityConstants.STAGE_PUBLISHED,
                IbmMqObservabilityConstants.OUTCOME_SUCCESS), 1);
        assertEquals(ObservabilityTestSupport.stage(IbmMqObservabilityConstants.STAGE_PUBLISHED,
                IbmMqObservabilityConstants.OUTCOME_FAILURE), 1);
        assertEquals(ObservabilityTestSupport.counter(IbmMqObservabilityConstants.METRIC_EVENT_BYTES_TRANSFERRED[0],
                Map.of(IbmMqObservabilityConstants.TAG_DIRECTION, IbmMqObservabilityConstants.DIRECTION_OUTBOUND,
                        IbmMqObservabilityConstants.TAG_DESTINATION_TEMPLATE, QUEUE,
                        IbmMqObservabilityConstants.TAG_SERVER_ADDRESS, "mq.example.com")), 11);
        // A publish has no consumer group
        assertEquals(ObservabilityTestSupport.series(IbmMqObservabilityConstants.METRIC_EVENTS[0],
                Map.of(IbmMqObservabilityConstants.TAG_CONSUMER_GROUP, NONE)), 2);
    }

    @Test
    public void testEventTotalTagKeysAreTheSameAtEveryStage() {
        IbmMqEventObserver queueManager = queueManager();
        IbmMqEventObserver queue = queueManager.forDestination(QUEUE,
                IbmMqObservabilityConstants.DESTINATION_KIND_QUEUE);
        queue.published(true, 3);
        queue.gotMessage(3, false, false, null);
        queue.gotMessage(3, false, true, null);
        queue.skipped();
        queueManager.disconnected(null);
        Set<Set<String>> keys = ObservabilityTestSupport.tagKeys(IbmMqObservabilityConstants.METRIC_EVENTS[0]);
        assertEquals(keys.size(), 1);
        Set<String> expected = Set.of("module", "protocol", "type", "server.address", "server.port",
                "destination.template", "destination.kind", "consumer.group", "destination.partition",
                "event.stage", "event.outcome", "event.outcome_reason", "handler.name", "event.type",
                "event.backfill");
        assertEquals(keys.iterator().next(), new java.util.TreeSet<>(expected));
    }

    @Test
    public void testGotMessageOnDelivery() {
        IbmMqEventObserver queue = queueManager().forDestination(QUEUE,
                IbmMqObservabilityConstants.DESTINATION_KIND_QUEUE);
        queue.gotMessage(5, false, false, null);
        assertEquals(ObservabilityTestSupport.stage(IbmMqObservabilityConstants.STAGE_RECEIVED,
                IbmMqObservabilityConstants.OUTCOME_SUCCESS), 1);
        assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_ACCEPTED, NONE), 1);
        assertEquals(queue.inflight(), 0);
        assertEquals(ObservabilityTestSupport.counter(IbmMqObservabilityConstants.METRIC_EVENT_BYTES_TRANSFERRED[0],
                Map.of(IbmMqObservabilityConstants.TAG_DIRECTION, IbmMqObservabilityConstants.DIRECTION_INBOUND)), 5);
    }

    @Test
    public void testBrowseIsNotSettled() {
        IbmMqEventObserver queue = queueManager().forDestination(QUEUE,
                IbmMqObservabilityConstants.DESTINATION_KIND_QUEUE);
        queue.gotMessage(5, true, true, null);
        assertEquals(ObservabilityTestSupport.stage(IbmMqObservabilityConstants.STAGE_RECEIVED,
                IbmMqObservabilityConstants.OUTCOME_SUCCESS), 1);
        assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_ACCEPTED, NONE), 0);
        assertEquals(queue.inflight(), 0);
    }

    @Test
    public void testSyncpointGetsAreSettledByDisconnect() {
        IbmMqEventObserver queueManager = queueManager();
        IbmMqEventObserver queue = queueManager.forDestination(QUEUE,
                IbmMqObservabilityConstants.DESTINATION_KIND_QUEUE);
        IbmMqEventObserver otherQueue = queueManager.forDestination("DEV.QUEUE.2",
                IbmMqObservabilityConstants.DESTINATION_KIND_QUEUE);
        queue.gotMessage(5, false, true, Map.of());
        otherQueue.gotMessage(5, false, true, null);
        // Both queues share the connection's unit of work
        assertEquals(queue.inflight(), 2);
        assertEquals(ObservabilityTestSupport.inflight(), 2.0);
        assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_ACCEPTED, NONE), 0);
        queueManager.disconnected(null);
        assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_ACCEPTED, NONE), 2);
        assertEquals(ObservabilityTestSupport.inflight(), 0.0);
        // A get that races the disconnect is not tracked, and takes the outcome the disconnect applied: committed
        queue.gotMessage(5, false, true, null);
        assertEquals(queue.inflight(), 0);
        assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_ACCEPTED, NONE), 3);
        assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_RELEASED, NONE), 0);
        assertEquals(ObservabilityTestSupport.inflight(), 0.0);
    }

    @Test
    public void testLateGetAfterAFailedDisconnectIsReleased() {
        IbmMqEventObserver queueManager = queueManager();
        IbmMqEventObserver queue = queueManager.forDestination(QUEUE,
                IbmMqObservabilityConstants.DESTINATION_KIND_QUEUE);
        queueManager.disconnected(mqException(CMQC.MQRC_CONNECTION_BROKEN));
        queue.gotMessage(5, false, true, null);
        assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_RELEASED,
                IbmMqObservabilityConstants.REASON_COMMIT_FAILED), 1);
    }

    @Test
    public void testInflightCountsMessagesPastTheTrackingCap() {
        IbmMqEventObserver service = service(IbmMqEventObserver.Settlement.CLIENT_ACKNOWLEDGE);
        int delivered = IbmMqObservabilityConstants.MAX_TRACKED_MESSAGES + 2;
        for (int i = 0; i < delivered; i++) {
            service.delivered(1, null);
        }
        // Every pending message is in flight, also those kept without a span source
        assertEquals(ObservabilityTestSupport.inflight(), (double) delivered);
        IbmMqPendingSettlements.Drained drained = service.acknowledged(null);
        assertEquals(drained.count(), delivered);
        assertFalse(drained.complete());
        assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_ACCEPTED, NONE), delivered);
        assertEquals(ObservabilityTestSupport.inflight(), 0.0);
    }

    @Test
    public void testMessageCarriesTheObserverOfItsSession() {
        IbmMqEventObserver sessionA = service(IbmMqEventObserver.Settlement.CLIENT_ACKNOWLEDGE);
        IbmMqEventObserver sessionB = service(IbmMqEventObserver.Settlement.CLIENT_ACKNOWLEDGE);
        io.ballerina.runtime.api.values.BMap<io.ballerina.runtime.api.values.BString, Object> message =
                io.ballerina.runtime.api.creators.ValueCreator.createMapValue();
        assertSame(IbmMqEventObserver.ofMessage(message, sessionB), sessionB);
        sessionA.attachToMessage(message);
        assertSame(IbmMqEventObserver.ofMessage(message, sessionB), sessionA);
        assertSame(IbmMqEventObserver.ofMessage(null, sessionB), sessionB);
        // Each session orders its own settlements
        assertNotSame(sessionA.settlementLock(), sessionB.settlementLock());
        // The shared disabled observer is never attached
        io.ballerina.runtime.api.values.BMap<io.ballerina.runtime.api.values.BString, Object> other =
                io.ballerina.runtime.api.creators.ValueCreator.createMapValue();
        IbmMqEventObserver.disabled().attachToMessage(other);
        assertSame(IbmMqEventObserver.ofMessage(other, sessionB), sessionB);
    }

    @Test
    public void testSeparateConnectionHasItsOwnLink() {
        IbmMqEventObserver queueManager = queueManager();
        queueManager.linkState(true);
        IbmMqEventObserver topic = queueManager.forDestination("DEV.TOPIC.1",
                IbmMqObservabilityConstants.DESTINATION_KIND_TOPIC);
        IbmMqEventObserver jmsConnection = topic.separateConnection();
        assertEquals(jmsConnection.linkStateName(), "NEW");
        jmsConnection.linkState(true);
        assertEquals(ObservabilityTestSupport.linksActive(), 2.0);
        // A failure of the JMS connection leaves the queue manager's connection up
        jmsConnection.failed(mqException(CMQC.MQRC_CONNECTION_BROKEN));
        assertEquals(jmsConnection.linkStateName(), "DOWN");
        assertEquals(queueManager.linkStateName(), "UP");
        assertEquals(ObservabilityTestSupport.linksActive(), 1.0);
        assertTrue(jmsConnection.isEnabled());
    }

    @Test
    public void testFailedDisconnectReleasesTheUnitOfWork() {
        IbmMqEventObserver queueManager = queueManager();
        queueManager.forDestination(QUEUE, IbmMqObservabilityConstants.DESTINATION_KIND_QUEUE)
                .gotMessage(5, false, true, null);
        queueManager.disconnected(mqException(CMQC.MQRC_CONNECTION_BROKEN));
        assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_RELEASED,
                IbmMqObservabilityConstants.REASON_COMMIT_FAILED), 1);
        assertEquals(ObservabilityTestSupport.inflight(), 0.0);
        assertEquals(queueManager.linkStateName(), "CLOSED");
    }

    @Test
    public void testListenerOnDelivery() {
        IbmMqEventObserver service = service(IbmMqEventObserver.Settlement.ON_DELIVERY);
        service.delivered(4, null);
        assertEquals(ObservabilityTestSupport.counter(IbmMqObservabilityConstants.METRIC_EVENTS[0], Map.of(
                IbmMqObservabilityConstants.TAG_EVENT_STAGE, IbmMqObservabilityConstants.STAGE_SETTLED,
                IbmMqObservabilityConstants.TAG_HANDLER_NAME, IbmMqObservabilityConstants.HANDLER_ON_MESSAGE,
                IbmMqObservabilityConstants.TAG_TYPE, IbmMqObservabilityConstants.TYPE_LISTENER)), 1);
        // JMS ignores an acknowledge and has no transaction outside those modes
        assertNull(service.acknowledged(null));
        assertNull(service.transactionEnded(true, null));
    }

    @Test
    public void testClientAcknowledgeSettlesEveryConsumedMessage() {
        IbmMqEventObserver service = service(IbmMqEventObserver.Settlement.CLIENT_ACKNOWLEDGE);
        service.delivered(4, null);
        service.delivered(4, null);
        service.delivered(4, null);
        assertEquals(service.inflight(), 3);
        assertEquals(ObservabilityTestSupport.inflight(), 3.0);
        IbmMqPendingSettlements.Drained drained = service.acknowledged(null);
        assertEquals(drained.count(), 3);
        assertTrue(drained.complete());
        assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_ACCEPTED, NONE), 3);
        assertEquals(ObservabilityTestSupport.inflight(), 0.0);
        assertNull(service.transactionEnded(true, null));
    }

    @Test
    public void testFailedAcknowledgeReleasesTheMessages() {
        IbmMqEventObserver service = service(IbmMqEventObserver.Settlement.CLIENT_ACKNOWLEDGE);
        service.linkState(true);
        service.delivered(4, null);
        JMSException failure = new JMSException("JMSWMQ2002");
        failure.setLinkedException(mqException(CMQC.MQRC_CONNECTION_BROKEN));
        service.acknowledged(failure);
        assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_RELEASED,
                IbmMqObservabilityConstants.REASON_ACK_FAILED), 1);
        assertEquals(ObservabilityTestSupport.inflight(), 0.0);
        assertEquals(service.linkStateName(), "DOWN");
    }

    @Test
    public void testTransactions() {
        IbmMqEventObserver service = service(IbmMqEventObserver.Settlement.TRANSACTED);
        service.delivered(4, null);
        service.delivered(4, null);
        assertEquals(service.transactionEnded(true, null).count(), 2);
        assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_ACCEPTED, NONE), 2);
        service.delivered(4, null);
        assertEquals(service.transactionEnded(false, null).count(), 1);
        assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_RELEASED, NONE), 1);
        service.delivered(4, null);
        service.transactionEnded(true, new JMSException("rolled back"));
        assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_RELEASED,
                IbmMqObservabilityConstants.REASON_COMMIT_FAILED), 1);
        assertEquals(ObservabilityTestSupport.inflight(), 0.0);
        assertNull(service.acknowledged(null));
    }

    @Test
    public void testCloseReleasesUnsettledMessagesOnce() {
        IbmMqEventObserver service = service(IbmMqEventObserver.Settlement.CLIENT_ACKNOWLEDGE);
        service.delivered(4, null);
        service.delivered(4, null);
        service.closed();
        assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_RELEASED, NONE), 2);
        assertEquals(ObservabilityTestSupport.inflight(), 0.0);
        // A settlement after the stop does not count the messages again
        assertEquals(service.acknowledged(null).count(), 0);
        assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_ACCEPTED, NONE), 0);
        // A delivery that races the stop is not tracked, and goes back to the queue manager
        service.delivered(4, null);
        assertEquals(service.inflight(), 0);
        assertEquals(ObservabilityTestSupport.settled(IbmMqObservabilityConstants.OUTCOME_RELEASED, NONE), 3);
        assertEquals(ObservabilityTestSupport.inflight(), 0.0);
    }

    @Test
    public void testSkipped() {
        IbmMqEventObserver service = service(IbmMqEventObserver.Settlement.ON_DELIVERY);
        service.skipped();
        assertEquals(ObservabilityTestSupport.counter(IbmMqObservabilityConstants.METRIC_EVENTS[0], Map.of(
                IbmMqObservabilityConstants.TAG_EVENT_STAGE, IbmMqObservabilityConstants.STAGE_RECEIVED,
                IbmMqObservabilityConstants.TAG_EVENT_OUTCOME, IbmMqObservabilityConstants.OUTCOME_SKIPPED,
                IbmMqObservabilityConstants.TAG_EVENT_OUTCOME_REASON,
                IbmMqObservabilityConstants.REASON_VALIDATION_FAILED)), 1);
    }

    @Test
    public void testPolled() {
        IbmMqEventObserver listener = listener();
        IbmMqEventObserver service = listener.forService(QUEUE, IbmMqObservabilityConstants.DESTINATION_KIND_QUEUE,
                null, IbmMqEventObserver.Settlement.ON_DELIVERY);
        service.polled(System.nanoTime() - 1_000_000, null);
        assertEquals(listener.linkStateName(), "UP");
        JMSException failure = new JMSException("JMSWMQ2002");
        failure.setLinkedException(mqException(CMQC.MQRC_Q_MGR_NOT_AVAILABLE));
        service.polled(System.nanoTime(), failure);
        assertEquals(listener.linkStateName(), "DOWN");
        assertEquals(ObservabilityTestSupport.series(
                IbmMqObservabilityConstants.METRIC_INTERNAL_OPERATION_DURATION[0], Map.of(
                        IbmMqObservabilityConstants.TAG_OPERATION_TYPE, IbmMqObservabilityConstants.OPERATION_POLL,
                        IbmMqObservabilityConstants.TAG_ERROR_TYPE, "JMSException")), 1);
        assertEquals(ObservabilityTestSupport.series(
                IbmMqObservabilityConstants.METRIC_INTERNAL_OPERATION_DURATION[0], Map.of(
                        IbmMqObservabilityConstants.TAG_ERROR_TYPE, NONE)), 1);
    }

    @Test
    public void testLinkState() {
        IbmMqEventObserver listener = listener();
        assertEquals(ObservabilityTestSupport.series(IbmMqObservabilityConstants.METRIC_LINKS_ACTIVE[0],
                Map.of(IbmMqObservabilityConstants.TAG_LINK_KIND, IbmMqObservabilityConstants.LINK_CONNECTION,
                        IbmMqObservabilityConstants.TAG_DESTINATION_TEMPLATE, NONE)), 1);
        assertEquals(ObservabilityTestSupport.linksActive(), 0.0);
        assertEquals(listener.linkStateName(), "NEW");
        // A failure while the link is new does not take a link that was never up
        listener.failed(mqException(CMQC.MQRC_CONNECTION_BROKEN));
        assertEquals(ObservabilityTestSupport.linksActive(), 0.0);
        listener.linkState(true);
        listener.linkState(true);
        assertEquals(ObservabilityTestSupport.linksActive(), 1.0);
        listener.failed(mqException(CMQC.MQRC_UNKNOWN_OBJECT_NAME));
        assertEquals(listener.linkStateName(), "UP");
        listener.failed(mqException(CMQC.MQRC_CONNECTION_BROKEN));
        assertEquals(ObservabilityTestSupport.linksActive(), 0.0);
        listener.linkState(true);
        assertEquals(ObservabilityTestSupport.linksActive(), 1.0);
        // A service's close leaves the listener's link alone
        IbmMqEventObserver service = listener.forService(QUEUE, IbmMqObservabilityConstants.DESTINATION_KIND_QUEUE,
                null, IbmMqEventObserver.Settlement.ON_DELIVERY);
        service.closed();
        assertEquals(ObservabilityTestSupport.linksActive(), 1.0);
        listener.closed();
        assertEquals(ObservabilityTestSupport.linksActive(), 0.0);
        listener.linkState(true);
        assertEquals(listener.linkStateName(), "CLOSED");
        assertEquals(ObservabilityTestSupport.linksActive(), 0.0);
    }

    @Test
    public void testDisabledObserver() {
        IbmMqEventObserver disabled = IbmMqEventObserver.of(null);
        assertSame(disabled, IbmMqEventObserver.disabled());
        disabled.published(true, 1);
        disabled.gotMessage(1, false, true, null);
        disabled.delivered(1, null);
        disabled.skipped();
        disabled.polled(System.nanoTime(), null);
        disabled.disconnected(null);
        disabled.closed();
        disabled.linkState(true);
        assertNull(disabled.acknowledged(null));
        assertNull(disabled.transactionEnded(true, null));
        assertEquals(ObservabilityTestSupport.series(IbmMqObservabilityConstants.METRIC_EVENTS[0], Map.of()), 0);
        // The shared disabled observer is never attached to an object
        BObject object = ObservabilityTestSupport.nativeDataObject();
        disabled.shareWith(object);
        assertSame(IbmMqEventObserver.of(object), disabled);
    }

    @Test
    public void testAttachAndShare() {
        BObject queueManager = ObservabilityTestSupport.nativeDataObject();
        IbmMqEventObserver.attachToQueueManager(queueManager, "localhost", 1414);
        IbmMqEventObserver observer = IbmMqEventObserver.of(queueManager);
        assertNotSame(observer, IbmMqEventObserver.disabled());
        assertEquals(observer.getServerAddress(), "localhost");
        BObject queue = ObservabilityTestSupport.nativeDataObject();
        observer.attachDestination(queue, QUEUE, IbmMqObservabilityConstants.DESTINATION_KIND_QUEUE);
        assertEquals(IbmMqEventObserver.of(queue).getDestination(), QUEUE);
        BObject listener = ObservabilityTestSupport.nativeDataObject();
        IbmMqEventObserver.attachToListener(listener, "localhost", 1414);
        assertEquals(IbmMqEventObserver.of(listener).getType(), IbmMqObservabilityConstants.TYPE_LISTENER);
        BObject caller = ObservabilityTestSupport.nativeDataObject();
        IbmMqEventObserver service = IbmMqEventObserver.of(listener).forService("DEV.TOPIC.1",
                IbmMqObservabilityConstants.DESTINATION_KIND_TOPIC, "sub1",
                IbmMqEventObserver.Settlement.TRANSACTED);
        service.shareWith(caller);
        assertSame(IbmMqEventObserver.of(caller), service);
        assertEquals(service.getConsumerGroup(), "sub1");
        assertEquals(service.getSettlement(), IbmMqEventObserver.Settlement.TRANSACTED);
    }

    @Test
    public void testInflightCarriesTheConsumerGroup() {
        IbmMqEventObserver service = listener().forService("DEV.TOPIC.1",
                IbmMqObservabilityConstants.DESTINATION_KIND_TOPIC, "sub1",
                IbmMqEventObserver.Settlement.CLIENT_ACKNOWLEDGE);
        service.delivered(1, null);
        assertEquals(ObservabilityTestSupport.gauge(IbmMqObservabilityConstants.METRIC_INPROGRESS[0], Map.of(
                IbmMqObservabilityConstants.TAG_CONSUMER_GROUP, "sub1",
                IbmMqObservabilityConstants.TAG_DESTINATION_PARTITION, NONE,
                IbmMqObservabilityConstants.TAG_DESTINATION_KIND, IbmMqObservabilityConstants.DESTINATION_KIND_TOPIC)),
                1.0);
    }

    @Test
    public void testTagRuntimeContext() {
        IbmMqEventObserver queue = queueManager().forDestination(QUEUE,
                IbmMqObservabilityConstants.DESTINATION_KIND_QUEUE);
        ObserverContext context = new ObserverContext();
        queue.tagRuntimeContext(context);
        Map<String, String> tags = new HashMap<>();
        for (Tag tag : context.getAllTags()) {
            tags.put(tag.getKey(), tag.getValue());
        }
        assertEquals(tags.get(IbmMqObservabilityConstants.TAG_MODULE), IbmMqObservabilityConstants.MODULE_IBMMQ);
        assertEquals(tags.get(IbmMqObservabilityConstants.TAG_PROTOCOL), IbmMqObservabilityConstants.PROTOCOL_IBMMQ);
        assertEquals(tags.get(IbmMqObservabilityConstants.TAG_TYPE), IbmMqObservabilityConstants.TYPE_CLIENT);
        assertEquals(tags.get(IbmMqObservabilityConstants.TAG_DESTINATION_TEMPLATE), QUEUE);
        queue.tagRuntimeContext(null);
        // With observability off, a client call is never tagged and no context is created
        assertNull(queue.tagRuntimeCall(null));
    }
}
