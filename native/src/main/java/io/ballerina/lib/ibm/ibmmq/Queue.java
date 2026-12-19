/*
 * Copyright (c) 2023, WSO2 LLC. (http://www.wso2.org) All Rights Reserved.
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

package io.ballerina.lib.ibm.ibmmq;

import com.ibm.mq.MQQueue;
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;

/**
 * Representation of {@link com.ibm.mq.MQQueue} with utility methods to invoke as inter-op functions.
 */
public class Queue {
    private static final String KIND = "queue";

    public static Object put(Environment environment, BObject queueObject, BMap<BString, Object> message,
                             long options) {
        MQQueue queue = (MQQueue) queueObject.getNativeData(Constants.NATIVE_QUEUE);
        return DestinationOperations.put(environment, queueObject, queue, message, options, KIND, false);
    }

    public static Object get(Environment environment, BObject queueObject, BMap<BString, Object> bGetMsgOptions) {
        MQQueue queue = (MQQueue) queueObject.getNativeData(Constants.NATIVE_QUEUE);
        return DestinationOperations.get(environment, queueObject, queue, bGetMsgOptions, KIND);
    }

    public static Object close(Environment env, BObject queueObject) {
        MQQueue queue = (MQQueue) queueObject.getNativeData(Constants.NATIVE_QUEUE);
        return DestinationOperations.close(env, queueObject, queue, KIND);
    }
}
