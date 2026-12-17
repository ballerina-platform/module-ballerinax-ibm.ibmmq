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

import io.ballerina.runtime.observability.ObservabilityConstants;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.tracer.BSpan;

import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Observer context of one listener handler run. The runtime starts the handler span from it as a child of the span
 * that put the message, and the per-message tags are added once the span exists.
 *
 * @since 1.5.0
 */
class IbmMqDeliveryObserverContext extends ObserverContext {

    private static final Logger LOGGER = Logger.getLogger(IbmMqDeliveryObserverContext.class.getName());

    private final Map<String, String> spanTags;

    IbmMqDeliveryObserverContext(Map<String, String> traceContext, Map<String, String> spanTags) {
        if (traceContext != null && !traceContext.isEmpty()) {
            addProperty(ObservabilityConstants.PROPERTY_TRACE_PROPERTIES, traceContext);
        }
        this.spanTags = spanTags;
    }

    @Override
    public void setSpan(BSpan span) {
        super.setSpan(span);
        if (span == null) {
            return;
        }
        try {
            span.addTags(spanTags);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to tag an IBM MQ handler span", t);
        }
    }
}
