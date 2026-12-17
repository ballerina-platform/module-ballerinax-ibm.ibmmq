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

import io.ballerina.runtime.observability.ObserverContext;

import static io.ballerina.lib.ibm.ibmmq.observability.IbmMqObservabilityConstants.NONE;

/**
 * Observer context of an {@code event_*} metric, with the identity and server tags set.
 *
 * @since 1.5.0
 */
class IbmMqEventObserverContext extends ObserverContext {

    IbmMqEventObserverContext(String type, String serverAddress, String serverPort) {
        addTag(IbmMqObservabilityConstants.TAG_MODULE, IbmMqObservabilityConstants.MODULE_IBMMQ);
        addTag(IbmMqObservabilityConstants.TAG_PROTOCOL, IbmMqObservabilityConstants.PROTOCOL_IBMMQ);
        addTag(IbmMqObservabilityConstants.TAG_TYPE, type);
        addTag(IbmMqObservabilityConstants.TAG_SERVER_ADDRESS, serverAddress != null ? serverAddress : NONE);
        addTag(IbmMqObservabilityConstants.TAG_SERVER_PORT, serverPort != null ? serverPort : NONE);
    }

    IbmMqEventObserverContext(String type, String serverAddress, String serverPort, String destination,
                              String destinationKind) {
        this(type, serverAddress, serverPort);
        addTag(IbmMqObservabilityConstants.TAG_DESTINATION_TEMPLATE,
                destination != null && !destination.isEmpty() ? destination : NONE);
        addTag(IbmMqObservabilityConstants.TAG_DESTINATION_KIND, destinationKind != null ? destinationKind : NONE);
    }
}
