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
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.utils.TypeUtils;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.ObserverContext;

import java.util.Locale;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.jms.JMSException;

import static io.ballerina.lib.ibm.ibmmq.observability.IbmMqObservabilityConstants.NONE;

/**
 * Records the {@code event_*} metrics of one queue manager client, queue or topic, listener or listener service. It
 * is kept in the Ballerina object's native data; {@link #of(BObject)} returns an observer that records nothing when
 * there is none. Every public entry point catches what it throws, so observability never fails a messaging call.
 *
 * @since 1.5.0
 */
public final class IbmMqEventObserver {

    private static final Logger LOGGER = Logger.getLogger(IbmMqEventObserver.class.getName());
    private static final String NATIVE_DATA_KEY = "IbmMqEventObserver";
    private static final int MAX_CAUSE_DEPTH = 10;
    // Reason codes that say the queue manager cannot be reached over this connection
    private static final Set<Integer> UNREACHABLE_REASONS = Set.of(
            CMQC.MQRC_CONNECTION_BROKEN, CMQC.MQRC_Q_MGR_NOT_AVAILABLE, CMQC.MQRC_HOST_NOT_AVAILABLE,
            CMQC.MQRC_Q_MGR_QUIESCING, CMQC.MQRC_Q_MGR_STOPPING, CMQC.MQRC_CONNECTION_QUIESCING,
            CMQC.MQRC_CONNECTION_STOPPING, CMQC.MQRC_HCONN_ERROR, CMQC.MQRC_RECONNECT_FAILED);
    private static final IbmMqEventObserver DISABLED = new IbmMqEventObserver(false,
            IbmMqObservabilityConstants.TYPE_CLIENT, NONE, NONE, null, null, null, Settlement.ON_DELIVERY, null,
            null, true);

    /**
     * Who settles a received message, which decides whether it is in flight and when it counts as settled.
     */
    public enum Settlement {
        /** IBM MQ removes the message as it is delivered: a destructive get, AUTO or DUPS_OK acknowledge. */
        ON_DELIVERY,
        /** The application acknowledges the session's messages with {@code caller->acknowledge()}. */
        CLIENT_ACKNOWLEDGE,
        /** A commit or rollback of the transacted session settles every message received in it. */
        TRANSACTED,
        /** Gets under syncpoint join the connection's unit of work, which a disconnect commits. */
        UNIT_OF_WORK
    }

    private enum LinkState { NEW, UP, DOWN, CLOSED }

    private final boolean enabled;
    private final String type;
    private final String serverAddress;
    private final String serverPort;
    private final String destinationName;
    private final String destination;
    private final String destinationKind;
    private final String consumerGroup;
    private final Settlement settlement;
    // The messages this observer's session or connection settles together, or null when they are settled on delivery
    private final IbmMqPendingSettlements pending;
    // The observer that keeps the link state of the connection: itself, or the queue manager's or listener's
    private final IbmMqEventObserver linkOwner;
    // Whether closing this observer closes the connection's link: not for a queue, topic or service
    private final boolean closesLink;

    private LinkState linkState = LinkState.NEW;
    // Orders a settlement (the JMS call and its record) against the close of the same session
    private final Object settlementLock = new Object();

    private IbmMqEventObserver(boolean enabled, String type, String serverAddress, String serverPort,
                               String destinationName, String destinationKind, String consumerGroup,
                               Settlement settlement, IbmMqPendingSettlements pending, IbmMqEventObserver linkOwner,
                               boolean closesLink) {
        this.enabled = enabled;
        this.type = type;
        this.serverAddress = serverAddress;
        this.serverPort = serverPort;
        this.destinationName = isBlank(destinationName) ? NONE : destinationName.trim();
        this.destination = destinationTemplate(destinationName);
        this.destinationKind = destinationKind == null ? NONE : destinationKind;
        this.consumerGroup = isBlank(consumerGroup) ? NONE : consumerGroup;
        this.settlement = settlement;
        this.pending = pending;
        this.linkOwner = linkOwner == null ? this : linkOwner;
        this.closesLink = closesLink;
    }

    /**
     * Creates the observer of a queue manager connection made by a client, attaches it to the Ballerina object and
     * marks its link up. Gets under syncpoint on any of its queues or topics join its unit of work.
     */
    public static void attachToQueueManager(BObject queueManager, String host, long port) {
        attachConnection(queueManager, IbmMqObservabilityConstants.TYPE_CLIENT, host, port,
                Settlement.UNIT_OF_WORK);
    }

    /**
     * Creates the observer of a listener's JMS connection, attaches it to the Ballerina object and marks its link up.
     */
    public static void attachToListener(BObject listener, String host, long port) {
        attachConnection(listener, IbmMqObservabilityConstants.TYPE_LISTENER, host, port, Settlement.ON_DELIVERY);
    }

    private static void attachConnection(BObject object, String type, String host, long port,
                                         Settlement settlement) {
        try {
            IbmMqEventObserver observer = connection(isObserved(), type, host, port, settlement);
            observer.shareWith(object);
            observer.linkState(true);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to attach an IBM MQ event observer", t);
        }
    }

    /**
     * Creates the observer of a connection and registers its link at 0, so the liveness check reads 0 instead of
     * no data until the link is up.
     */
    static IbmMqEventObserver connection(boolean enabled, String type, String host, long port,
                                         Settlement settlement) {
        String[] server = parseServer(host, port);
        IbmMqEventObserver observer = new IbmMqEventObserver(enabled, type, server[0], server[1], null, null, null,
                settlement, settlement == Settlement.UNIT_OF_WORK ? new IbmMqPendingSettlements() : null, null,
                true);
        observer.registerLink();
        return observer;
    }

    /**
     * Creates the observer of one queue or topic of this queue manager connection.
     */
    IbmMqEventObserver forDestination(String destinationName, String destinationKind) {
        return new IbmMqEventObserver(enabled, type, serverAddress, serverPort, destinationName, destinationKind,
                null, settlement, pending, linkOwner, false);
    }

    /**
     * Attaches the observer of one queue or topic of this queue manager connection to its Ballerina object.
     */
    public void attachDestination(BObject object, String destinationName, String destinationKind) {
        try {
            forDestination(destinationName, destinationKind).shareWith(object);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to attach an IBM MQ destination observer", t);
        }
    }

    /**
     * Creates the observer of a service attached to this listener. Its link is the listener's connection, which the
     * service does not close; its session settles its own messages.
     */
    public IbmMqEventObserver forService(String destinationName, String destinationKind, String consumerGroup,
                                         Settlement settlement) {
        try {
            return new IbmMqEventObserver(enabled, type, serverAddress, serverPort, destinationName,
                    destinationKind, consumerGroup, settlement,
                    settlement == Settlement.ON_DELIVERY ? null : new IbmMqPendingSettlements(), linkOwner, false);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to create an IBM MQ service observer", t);
            return new IbmMqEventObserver(false, type, NONE, NONE, null, null, null, Settlement.ON_DELIVERY, null,
                    null, false);
        }
    }

    /**
     * Attaches this observer to a Ballerina object, such as the Caller of a listener service.
     */
    public void shareWith(BObject object) {
        if (object != null && this != DISABLED) {
            object.addNativeData(NATIVE_DATA_KEY, this);
        }
    }

    /**
     * Returns the observer attached to a Ballerina object, or one that records nothing.
     */
    public static IbmMqEventObserver of(BObject object) {
        Object observer = object == null ? null : object.getNativeData(NATIVE_DATA_KEY);
        return observer instanceof IbmMqEventObserver ibmMqEventObserver ? ibmMqEventObserver : DISABLED;
    }

    /**
     * Attaches this observer to the message record a listener service delivered, so a settlement of the message is
     * recorded against the session it came from, whichever Caller it is passed to.
     */
    public void attachToMessage(BMap<?, ?> message) {
        if (message != null && this != DISABLED) {
            message.addNativeData(NATIVE_DATA_KEY, this);
        }
    }

    /**
     * Returns the observer of the session a message record was delivered on, or the given fallback when the record
     * carries none.
     */
    public static IbmMqEventObserver ofMessage(BMap<?, ?> message, IbmMqEventObserver fallback) {
        Object observer = message == null ? null : message.getNativeData(NATIVE_DATA_KEY);
        return observer instanceof IbmMqEventObserver ibmMqEventObserver ? ibmMqEventObserver : fallback;
    }

    /**
     * Creates the observer of another connection this client opens to the same queue manager, such as the JMS
     * connection of a topic's {@code send}, with its own link state, and registers its link.
     */
    public IbmMqEventObserver separateConnection() {
        try {
            IbmMqEventObserver observer = new IbmMqEventObserver(enabled, type, serverAddress, serverPort,
                    destinationName, destinationKind, null, Settlement.ON_DELIVERY, null, null, true);
            observer.registerLink();
            return observer;
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to create an IBM MQ connection observer", t);
            return new IbmMqEventObserver(false, type, NONE, NONE, null, null, null, Settlement.ON_DELIVERY, null,
                    null, false);
        }
    }

    /**
     * The lock under which a settlement runs its JMS call and records it, and under which the session is closed and
     * its unsettled messages released, so a settlement that succeeds is never also counted as released.
     */
    public Object settlementLock() {
        return settlementLock;
    }

    /**
     * Whether this observer records anything, so callers can skip work only it needs.
     */
    public boolean isEnabled() {
        return enabled;
    }

    static IbmMqEventObserver disabled() {
        return DISABLED;
    }

    // Tracing needs the tracked messages too, to link a settlement to them; each metric checks that metrics are on
    private static boolean isObserved() {
        return ObserveUtils.isObservabilityEnabled();
    }

    String getType() {
        return type;
    }

    String getServerAddress() {
        return serverAddress;
    }

    String getServerPort() {
        return serverPort;
    }

    String getDestination() {
        return destination;
    }

    String getDestinationName() {
        return destinationName;
    }

    String getDestinationKind() {
        return destinationKind;
    }

    String getConsumerGroup() {
        return consumerGroup;
    }

    Settlement getSettlement() {
        return settlement;
    }

    private boolean isListener() {
        return IbmMqObservabilityConstants.TYPE_LISTENER.equals(type);
    }

    private String handlerName() {
        return isListener() ? IbmMqObservabilityConstants.HANDLER_ON_MESSAGE : NONE;
    }

    /**
     * Records one message put or sent, or not.
     *
     * @param bytes the payload size of a message that was sent
     */
    public void published(boolean success, long bytes) {
        if (!enabled) {
            return;
        }
        try {
            IbmMqMetricsUtil.reportEventStage(eventContext(IbmMqObservabilityConstants.STAGE_PUBLISHED),
                    IbmMqObservabilityConstants.STAGE_PUBLISHED, success ? IbmMqObservabilityConstants.OUTCOME_SUCCESS
                            : IbmMqObservabilityConstants.OUTCOME_FAILURE, NONE, NONE, 1);
            if (success) {
                IbmMqMetricsUtil.reportBytesTransferred(destinationContext(),
                        IbmMqObservabilityConstants.DIRECTION_OUTBOUND, bytes);
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an IBM MQ publish", t);
        }
    }

    /**
     * Records one message a client got from a queue or topic.
     *
     * @param browsed    whether the get only browsed the message, which stays on the queue
     * @param syncpoint  whether the get joined the connection's unit of work, which a disconnect commits
     * @param spanSource the trace context of the get span, for the settlement to link to, or {@code null}
     */
    public void gotMessage(long bytes, boolean browsed, boolean syncpoint, Object spanSource) {
        if (!enabled) {
            return;
        }
        try {
            reportReceived(bytes);
            if (browsed) {
                // A browsed message is not taken from the queue: there is nothing to settle
                return;
            }
            if (syncpoint && pending != null) {
                track(spanSource);
            } else {
                reportSettled(IbmMqObservabilityConstants.OUTCOME_ACCEPTED, NONE, 1);
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an IBM MQ get", t);
        }
    }

    /**
     * Records one message a listener service received. It stays in flight until the application acknowledges it or
     * ends the session's transaction, unless it was acknowledged on delivery.
     *
     * @param spanSource the observer context of the handler run, for the settlement to link to, or {@code null}
     */
    public void delivered(long bytes, Object spanSource) {
        if (!enabled) {
            return;
        }
        try {
            reportReceived(bytes);
            if (settlement == Settlement.ON_DELIVERY || pending == null) {
                reportSettled(IbmMqObservabilityConstants.OUTCOME_ACCEPTED, NONE, 1);
            } else {
                track(spanSource);
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an IBM MQ delivery", t);
        }
    }

    /**
     * Records a received message the connector could not hand to the application because it could not be converted
     * to an {@code ibmmq:Message}. Its settlement is recorded as for any other message.
     */
    public void skipped() {
        if (!enabled) {
            return;
        }
        try {
            IbmMqMetricsUtil.reportEventStage(eventContext(IbmMqObservabilityConstants.STAGE_RECEIVED),
                    IbmMqObservabilityConstants.STAGE_RECEIVED, IbmMqObservabilityConstants.OUTCOME_SKIPPED,
                    IbmMqObservabilityConstants.REASON_VALIDATION_FAILED, NONE, 1);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record a skipped IBM MQ message", t);
        }
    }

    /**
     * Records a receive the listener made on its own, and judges the link from it.
     */
    public void polled(long startNanos, Throwable error) {
        if (!enabled) {
            return;
        }
        try {
            IbmMqMetricsUtil.reportInternalOperationDuration(destinationContext(),
                    IbmMqObservabilityConstants.OPERATION_POLL, errorType(error), seconds(startNanos));
            if (error == null) {
                linkState(true);
            } else {
                failed(error);
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an IBM MQ poll", t);
        }
    }

    /**
     * Records a {@code caller->acknowledge()}. In CLIENT_ACKNOWLEDGE mode it acknowledges every message the session
     * has consumed; a failure leaves them with the queue manager, which delivers them again. In any other mode JMS
     * ignores it.
     *
     * @return the messages settled, for the span of the call, or {@code null} when the call settles nothing
     */
    public IbmMqPendingSettlements.Drained acknowledged(Throwable error) {
        if (!enabled || settlement != Settlement.CLIENT_ACKNOWLEDGE || pending == null) {
            return null;
        }
        try {
            IbmMqPendingSettlements.Drained drained = pending.drain();
            if (error == null) {
                drained.settle(IbmMqObservabilityConstants.OUTCOME_ACCEPTED, NONE);
            } else {
                drained.settle(IbmMqObservabilityConstants.OUTCOME_RELEASED,
                        IbmMqObservabilityConstants.REASON_ACK_FAILED);
                failed(error);
            }
            return drained;
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an IBM MQ acknowledgement", t);
            return IbmMqPendingSettlements.Drained.EMPTY;
        }
    }

    /**
     * Records a {@code caller->commit()} or {@code rollback()} of a transacted session: the messages received in the
     * transaction are accepted by a commit, and released by a rollback or a failed commit.
     *
     * @return the messages settled, for the span of the call, or {@code null} when the session is not transacted
     */
    public IbmMqPendingSettlements.Drained transactionEnded(boolean commit, Throwable error) {
        if (!enabled || settlement != Settlement.TRANSACTED || pending == null) {
            return null;
        }
        try {
            IbmMqPendingSettlements.Drained drained = pending.drain();
            if (commit && error == null) {
                drained.settle(IbmMqObservabilityConstants.OUTCOME_ACCEPTED, NONE);
            } else {
                drained.settle(IbmMqObservabilityConstants.OUTCOME_RELEASED,
                        commit ? IbmMqObservabilityConstants.REASON_COMMIT_FAILED : NONE);
            }
            if (error != null) {
                failed(error);
            }
            return drained;
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record the end of an IBM MQ transaction", t);
            return IbmMqPendingSettlements.Drained.EMPTY;
        }
    }

    /**
     * Records a queue manager disconnect. It commits the connection's unit of work, so the messages got under
     * syncpoint are accepted, or released when the disconnect failed. The connection is no longer a link.
     */
    public void disconnected(Throwable error) {
        if (!enabled) {
            return;
        }
        try {
            if (pending != null) {
                if (error == null) {
                    pending.close(IbmMqObservabilityConstants.OUTCOME_ACCEPTED, NONE);
                } else {
                    pending.close(IbmMqObservabilityConstants.OUTCOME_RELEASED,
                            IbmMqObservabilityConstants.REASON_COMMIT_FAILED);
                }
            }
            if (closesLink) {
                linkOwner.linkClosed();
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an IBM MQ disconnect", t);
        }
    }

    /**
     * Records a listener service or listener being stopped. The session's unsettled messages go back to the queue
     * manager; a listener's connection is no longer a link. A later settlement of them is not counted again.
     */
    public void closed() {
        if (!enabled) {
            return;
        }
        try {
            if (pending != null) {
                pending.close(IbmMqObservabilityConstants.OUTCOME_RELEASED, NONE);
            }
            if (closesLink) {
                linkOwner.linkClosed();
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an IBM MQ close", t);
        }
    }

    // Called by IbmMqPendingSettlements for a message it tracked
    void settledTracked(String outcome, String reason) {
        reportSettled(outcome, reason, 1);
        reportInflight(-1);
    }

    // Called by IbmMqPendingSettlements for messages received past the tracking cap, in flight without a span source
    void settledUntracked(String outcome, String reason, int count) {
        reportSettled(outcome, reason, count);
        reportInflight(-count);
    }

    private void track(Object spanSource) {
        if (pending.add(this, spanSource) == IbmMqPendingSettlements.Added.CLOSED) {
            // Arrived as the session or connection closed: it takes the outcome the close applied to the rest
            reportSettled(pending.closedOutcome(), pending.closedReason(), 1);
        } else {
            // Tracked, or past the cap and settled with the next settlement: in flight either way
            reportInflight(1);
        }
    }

    int inflight() {
        return pending == null ? 0 : pending.size();
    }

    private void reportReceived(long bytes) {
        IbmMqMetricsUtil.reportEventStage(eventContext(IbmMqObservabilityConstants.STAGE_RECEIVED),
                IbmMqObservabilityConstants.STAGE_RECEIVED, IbmMqObservabilityConstants.OUTCOME_SUCCESS, NONE, NONE,
                1);
        IbmMqMetricsUtil.reportBytesTransferred(destinationContext(), IbmMqObservabilityConstants.DIRECTION_INBOUND,
                bytes);
    }

    private void reportSettled(String outcome, String reason, long count) {
        IbmMqMetricsUtil.reportEventStage(eventContext(IbmMqObservabilityConstants.STAGE_SETTLED),
                IbmMqObservabilityConstants.STAGE_SETTLED, outcome, reason, handlerName(), count);
    }

    // A delta, not a value: several clients on one destination share the series
    private void reportInflight(int delta) {
        if (delta == 0) {
            return;
        }
        IbmMqEventObserverContext observerContext = destinationContext();
        observerContext.addTag(IbmMqObservabilityConstants.TAG_CONSUMER_GROUP, consumerGroup);
        observerContext.addTag(IbmMqObservabilityConstants.TAG_DESTINATION_PARTITION, NONE);
        IbmMqMetricsUtil.reportInProgress(observerContext, IbmMqObservabilityConstants.INPROGRESS_INFLIGHT, delta);
    }

    /**
     * Moves the link of the connection up or down. A queue, topic or service moves its connection's link.
     */
    public void linkState(boolean up) {
        if (linkOwner != this) {
            linkOwner.linkState(up);
            return;
        }
        synchronized (this) {
            if (!enabled || linkState == LinkState.CLOSED) {
                return;
            }
            if (up && linkState != LinkState.UP) {
                IbmMqMetricsUtil.reportLinksActive(context(), 1);
                linkState = LinkState.UP;
            } else if (!up && linkState == LinkState.UP) {
                IbmMqMetricsUtil.reportLinksActive(context(), -1);
                linkState = LinkState.DOWN;
            }
        }
    }

    /**
     * Judges the link from a failed operation: it is down only when the failure says the queue manager cannot be
     * reached. A failure the queue manager answered, such as an unknown queue, proves the link is up.
     */
    public void failed(Throwable error) {
        try {
            if (isQueueManagerUnreachable(error)) {
                linkState(false);
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to judge the IBM MQ link", t);
        }
    }

    private synchronized void linkClosed() {
        if (!enabled || linkState == LinkState.CLOSED) {
            return;
        }
        if (linkState == LinkState.UP) {
            IbmMqMetricsUtil.reportLinksActive(context(), -1);
        }
        linkState = LinkState.CLOSED;
    }

    private void registerLink() {
        if (enabled) {
            IbmMqMetricsUtil.reportLinksActive(context(), 0);
        }
    }

    // The link state of the connection, for tests
    synchronized String linkStateName() {
        return linkOwner == this ? linkState.name() : linkOwner.linkStateName();
    }

    private IbmMqEventObserverContext context() {
        return new IbmMqEventObserverContext(type, serverAddress, serverPort);
    }

    private IbmMqEventObserverContext destinationContext() {
        return new IbmMqEventObserverContext(type, serverAddress, serverPort, destination, destinationKind);
    }

    private IbmMqEventObserverContext eventContext(String stage) {
        IbmMqEventObserverContext observerContext = destinationContext();
        observerContext.addTag(IbmMqObservabilityConstants.TAG_CONSUMER_GROUP,
                IbmMqObservabilityConstants.STAGE_PUBLISHED.equals(stage) ? NONE : consumerGroup);
        // IBM MQ has no partitions a client can see
        observerContext.addTag(IbmMqObservabilityConstants.TAG_DESTINATION_PARTITION, NONE);
        return observerContext;
    }

    /**
     * Adds the standard tags to the runtime's observer context of a handler run or client call, so the runtime's
     * own metrics can be filtered like the {@code event_*} metrics.
     */
    public void tagRuntimeContext(ObserverContext context) {
        if (context == null) {
            return;
        }
        context.addTag(IbmMqObservabilityConstants.TAG_MODULE, IbmMqObservabilityConstants.MODULE_IBMMQ);
        context.addTag(IbmMqObservabilityConstants.TAG_PROTOCOL, IbmMqObservabilityConstants.PROTOCOL_IBMMQ);
        context.addTag(IbmMqObservabilityConstants.TAG_TYPE, type);
        context.addTag(IbmMqObservabilityConstants.TAG_DESTINATION_TEMPLATE, destination);
        String instanceUrl = IbmMqMetricsUtil.getInstanceUrl();
        if (instanceUrl != null) {
            context.addTag(IbmMqObservabilityConstants.TAG_INSTANCE_URL, instanceUrl);
        }
    }

    /**
     * Tags the observer context of the client call running now and returns it, or {@code null} when the call is not
     * observed. A context is never created here.
     */
    ObserverContext tagRuntimeCall(Environment env) {
        if (!ObserveUtils.isObservabilityEnabled()) {
            return null;
        }
        try {
            ObserverContext context = ObserveUtils.getObserverContextOfCurrentFrame(env);
            tagRuntimeContext(context);
            return context;
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to tag an IBM MQ call", t);
            return null;
        }
    }

    /**
     * Whether a get with these options only browses, leaving the message on the queue.
     */
    public static boolean isBrowse(int getOptions) {
        return (getOptions & (CMQC.MQGMO_BROWSE_FIRST | CMQC.MQGMO_BROWSE_NEXT
                | CMQC.MQGMO_BROWSE_MSG_UNDER_CURSOR)) != 0;
    }

    /**
     * Whether a get with these options took the message under syncpoint, in the connection's unit of work.
     */
    public static boolean isSyncpoint(int getOptions, int persistence) {
        return (getOptions & CMQC.MQGMO_SYNCPOINT) != 0
                || ((getOptions & CMQC.MQGMO_SYNCPOINT_IF_PERSISTENT) != 0 && persistence == CMQC.MQPER_PERSISTENT);
    }

    private static double seconds(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000_000.0;
    }

    static String errorType(Throwable error) {
        if (error == null) {
            return NONE;
        }
        if (error instanceof BError bError) {
            String name = TypeUtils.getType(bError).getName();
            return name == null || name.isEmpty() ? IbmMqObservabilityConstants.OTHER_ERROR : name;
        }
        String name = error.getClass().getSimpleName();
        return name.isEmpty() ? IbmMqObservabilityConstants.OTHER_ERROR : name;
    }

    /**
     * Whether a failure says the queue manager cannot be reached: an IBM MQ reason code for a broken, stopping or
     * unavailable connection anywhere in the cause chain or in a JMS exception's linked exception.
     */
    static boolean isQueueManagerUnreachable(Throwable error) {
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (cause instanceof MQException mqException) {
                return UNREACHABLE_REASONS.contains(mqException.reasonCode);
            }
            Throwable next = cause.getCause();
            if (next == null && cause instanceof JMSException jmsException) {
                next = jmsException.getLinkedException();
            }
            cause = next;
        }
        return false;
    }

    /**
     * The low-cardinality name of a destination: queue names the queue manager generates for dynamic and temporary
     * queues are templated, and an unnamed destination is {@code none}.
     */
    static String destinationTemplate(String destinationName) {
        if (isBlank(destinationName)) {
            return NONE;
        }
        String name = destinationName.trim();
        if (name.startsWith("queue:///")) {
            // A JMS queue URI, as JMS gives the reply-to queue
            name = name.substring("queue:///".length());
            int query = name.indexOf('?');
            name = query >= 0 ? name.substring(0, query) : name;
        }
        return name.startsWith(IbmMqObservabilityConstants.GENERATED_QUEUE_PREFIX)
                ? IbmMqObservabilityConstants.GENERATED_QUEUE_PREFIX + "*" : name;
    }

    /**
     * Returns the lower-cased host and the port of a queue manager. The host may be a connection name list such as
     * {@code host1(1414),host2(1415)}, of which the first entry is used; a port in it wins over the configured one.
     */
    static String[] parseServer(String host, long port) {
        String configuredPort = port > 0 ? String.valueOf(port) : IbmMqObservabilityConstants.DEFAULT_PORT;
        if (isBlank(host)) {
            return new String[]{NONE, NONE};
        }
        String address = host.trim();
        int comma = address.indexOf(',');
        if (comma >= 0) {
            address = address.substring(0, comma).trim();
        }
        int scheme = address.indexOf("://");
        if (scheme >= 0) {
            address = address.substring(scheme + 3);
        }
        int at = address.lastIndexOf('@');
        if (at >= 0) {
            address = address.substring(at + 1);
        }
        String serverPort = configuredPort;
        int open = address.indexOf('(');
        if (open >= 0) {
            int close = address.indexOf(')', open);
            String inParentheses = address.substring(open + 1, close > open ? close : address.length()).trim();
            if (!inParentheses.isEmpty()) {
                serverPort = inParentheses;
            }
            address = address.substring(0, open).trim();
        }
        if (address.startsWith("[")) {
            int close = address.indexOf(']');
            if (close > 0) {
                address = address.substring(1, close);
            }
        }
        return address.isEmpty() ? new String[]{NONE, NONE}
                : new String[]{address.toLowerCase(Locale.ROOT), serverPort};
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
