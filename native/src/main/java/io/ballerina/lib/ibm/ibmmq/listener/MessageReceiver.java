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
import io.ballerina.runtime.observability.ObserverContext;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.jms.JMSException;
import javax.jms.Message;
import javax.jms.MessageConsumer;
import javax.jms.Session;

/**
 * A {MessageReceiver} periodically polls messages from the IBM MQ and dispatches the messages to the IBM MQ service
 * using the message dispatcher.
 *
 * @since 1.3.0.
 */
public class MessageReceiver {
    private static final long stopTimeout = 30000;

    private final ScheduledExecutorService executorService = Executors.newScheduledThreadPool(1);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final Session session;
    private final MessageConsumer consumer;
    private final MessageDispatcher messageDispatcher;
    private final long receiveInterval;
    private final long receiveTimeout;
    private final IbmMqEventObserver observer;

    private ScheduledFuture<?> pollingTaskFuture;

    public MessageReceiver(Session session, MessageConsumer consumer, MessageDispatcher messageDispatcher,
                           long pollingInterval, long receiveTimeout, IbmMqEventObserver observer) {
        this.session = session;
        this.consumer = consumer;
        this.messageDispatcher = messageDispatcher;
        this.receiveInterval = pollingInterval;
        this.receiveTimeout = receiveTimeout;
        this.observer = observer;
    }

    private void poll() {
        long startNanos = 0L;
        try {
            Message message = null;
            ObserverContext handlerContext = null;
            if (!closed.get()) {
                startNanos = System.nanoTime();
                // Not under the settlement lock: the receive can block, and a JMS session is single-threaded, so a
                // settlement cannot rightly run while it does
                message = this.consumer.receive(this.receiveTimeout);
                // The message is recorded before a settlement of this session, which settles every message it
                // consumed, can count it
                synchronized (this.observer.settlementLock()) {
                    this.observer.polled(startNanos, null);
                    if (Objects.nonNull(message)) {
                        handlerContext = this.messageDispatcher.registerDelivery(message);
                    }
                }
            }
            if (Objects.isNull(message)) {
                return;
            }
            Semaphore semaphore = new Semaphore(0);
            OnMsgCallback callback = new OnMsgCallback(semaphore);
            this.messageDispatcher.onMessage(message, handlerContext, callback);
            // We suspend execution of poll cycle here before moving to the next cycle.
            // Once we receive signal from BVM via OnMsgCallback this suspension is removed
            // We will move to the next polling cycle.
            try {
                semaphore.acquire();
            } catch (InterruptedException e) {
                this.messageDispatcher.onError(e);
                this.pollingTaskFuture.cancel(false);
            }
        } catch (JMSException e) {
            if (!closed.get()) {
                this.observer.polled(startNanos, e);
                this.messageDispatcher.onError(e);
                this.pollingTaskFuture.cancel(false);
            }
        }
    }

    public void consume() {
        this.pollingTaskFuture = this.executorService.scheduleAtFixedRate(
                this::poll, 0, this.receiveInterval, TimeUnit.MILLISECONDS);
    }

    public void stop() throws Exception {
        closed.set(true);
        if (Objects.nonNull(this.pollingTaskFuture) && !this.pollingTaskFuture.isCancelled()) {
            this.pollingTaskFuture.cancel(true);
        }
        try {
            // Closed first, and from this thread, as JMS allows: that ends a receive the poll is blocked in
            this.consumer.close();
        } finally {
            this.executorService.shutdown();
            try {
                boolean terminated = this.executorService.awaitTermination(stopTimeout, TimeUnit.MILLISECONDS);
                if (!terminated) {
                    this.executorService.shutdownNow();
                }
            } catch (InterruptedException e) {
                // (Re-)Cancel if current thread also interrupted
                this.executorService.shutdownNow();
                // Preserve interrupt status
                Thread.currentThread().interrupt();
            }
            // Under the settlement lock, so a settlement in progress is recorded before the close releases the rest
            synchronized (this.observer.settlementLock()) {
                try {
                    this.session.close();
                } finally {
                    // The session's unsettled messages go back to the queue manager, also when its close fails
                    this.observer.closed();
                }
            }
        }
    }
}
