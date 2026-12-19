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

package io.ballerina.lib.ibm.ibmmq.listener;

import org.testng.annotations.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotSame;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

/**
 * Tests the helper that calls a service method from a new virtual thread.
 */
public class MessageDispatcherTest {

    @Test
    public void testCallRunsOnANewVirtualThread() {
        AtomicReference<Thread> callThread = new AtomicReference<>();
        MessageDispatcher.CallOutcome outcome = MessageDispatcher.callOnNewThread(() -> {
            callThread.set(Thread.currentThread());
            return "done";
        });
        assertEquals(outcome.result(), "done");
        assertNull(outcome.failure());
        assertNotSame(callThread.get(), Thread.currentThread());
        assertTrue(callThread.get().isVirtual());
        // Each call gets its own thread
        AtomicReference<Thread> secondThread = new AtomicReference<>();
        MessageDispatcher.callOnNewThread(() -> {
            secondThread.set(Thread.currentThread());
            return null;
        });
        assertNotSame(secondThread.get(), callThread.get());
    }

    @Test
    public void testFailuresAreKeptUnchanged() {
        IllegalStateException failure = new IllegalStateException("panic");
        MessageDispatcher.CallOutcome outcome = MessageDispatcher.callOnNewThread(() -> {
            throw failure;
        });
        assertSame(outcome.failure(), failure);
        assertNull(outcome.result());
        AssertionError error = new AssertionError("error");
        assertSame(MessageDispatcher.callOnNewThread(() -> {
            throw error;
        }).failure(), error);
    }

    @Test
    public void testInterruptWaitsForTheCallAndIsKept() throws Exception {
        AtomicReference<Object> result = new AtomicReference<>();
        AtomicReference<Boolean> interrupted = new AtomicReference<>();
        Thread dispatcher = Thread.ofVirtual().start(() -> {
            Thread.currentThread().interrupt();
            result.set(MessageDispatcher.callOnNewThread(() -> {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "finished";
            }).result());
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        dispatcher.join();
        assertEquals(result.get(), "finished");
        assertTrue(interrupted.get());
    }
}
