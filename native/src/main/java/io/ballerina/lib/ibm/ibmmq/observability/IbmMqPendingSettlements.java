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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The messages received and not settled yet on one JMS session, or in the unit of work of one queue manager
 * connection. IBM MQ settles them together: a JMS {@code acknowledge()} acknowledges every message the session has
 * consumed, a commit or rollback ends the session's transaction, and a disconnect ends the connection's unit of work.
 *
 * @since 1.5.0
 */
final class IbmMqPendingSettlements {

    /**
     * A tracked message.
     *
     * @param observer   the observer of the destination it came from
     * @param spanSource the span that handed it out: the observer context of a handler run, or the trace context of
     *                   a get; {@code null} when it is not traced
     */
    record Entry(IbmMqEventObserver observer, Object spanSource) {
    }

    private final int maxTracked;
    private List<Entry> entries = new ArrayList<>();
    // Messages received past the tracking cap: not in flight, but still settled, by the observer that received them
    private Map<IbmMqEventObserver, Integer> untracked = new HashMap<>();
    private boolean closed = false;

    IbmMqPendingSettlements() {
        this(IbmMqObservabilityConstants.MAX_TRACKED_MESSAGES);
    }

    IbmMqPendingSettlements(int maxTracked) {
        this.maxTracked = maxTracked;
    }

    /**
     * Adds a received message.
     *
     * @return whether it is tracked, and so counted in flight; {@code false} past the cap or after close
     */
    synchronized boolean add(IbmMqEventObserver observer, Object spanSource) {
        if (closed) {
            return false;
        }
        if (entries.size() >= maxTracked) {
            untracked.merge(observer, 1, Integer::sum);
            return false;
        }
        entries.add(new Entry(observer, spanSource));
        return true;
    }

    /**
     * Takes every message received so far, which the settlement in progress settles. Empty after close, as closing
     * already counted them.
     */
    synchronized Drained drain() {
        Drained drained = new Drained(entries, untracked);
        entries = new ArrayList<>();
        untracked = new HashMap<>();
        return drained;
    }

    /**
     * Takes every message received so far and makes later additions and settlements no-ops.
     */
    synchronized Drained close() {
        Drained drained = drain();
        closed = true;
        return drained;
    }

    synchronized boolean isClosed() {
        return closed;
    }

    synchronized int size() {
        return entries.size();
    }

    /**
     * The messages one settlement settles.
     */
    static final class Drained {

        static final Drained EMPTY = new Drained(List.of(), Map.of());

        private final List<Entry> entries;
        private final Map<IbmMqEventObserver, Integer> untracked;

        Drained(List<Entry> entries, Map<IbmMqEventObserver, Integer> untracked) {
            this.entries = entries;
            this.untracked = untracked;
        }

        List<Entry> entries() {
            return entries;
        }

        /**
         * Whether every settled message was tracked, so its count is exact.
         */
        boolean complete() {
            return untracked.isEmpty();
        }

        int count() {
            int count = entries.size();
            for (int value : untracked.values()) {
                count += value;
            }
            return count;
        }

        void settle(String outcome, String reason) {
            for (Entry entry : entries) {
                entry.observer().settledTracked(outcome, reason);
            }
            untracked.forEach((observer, count) -> observer.settledUntracked(outcome, reason, count));
        }
    }
}
