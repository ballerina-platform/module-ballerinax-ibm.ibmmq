// Copyright (c) 2026, WSO2 LLC. (http://www.wso2.org).
//
// WSO2 LLC. licenses this file to you under the Apache License,
// Version 2.0 (the "License"); you may not use this file except
// in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

import ballerina/lang.runtime;
import ballerina/observe;
import ballerina/observe.mockextension;
import ballerina/test;

// Tests of the event_* metrics and the traces of the connector, against the test queue manager. Metrics and the mock
// tracer are turned on for the whole test run in tests/Config.toml.

const OBS_GROUP = "observability";
// The mock tracer cannot return spans in a GraalVM native image, so these run on the JVM only (see build.gradle)
const OBS_SPAN_GROUP = "observability-spans";

const OBS_CLIENT_QUEUE = "DEV.OBS.CLIENT";
const OBS_AUTO_QUEUE = "DEV.OBS.AUTO";
const OBS_ACK_QUEUE = "DEV.OBS.ACK";
const OBS_TX_QUEUE = "DEV.OBS.TX";
const OBS_ERR_QUEUE = "DEV.OBS.ERR";
const OBS_ROLLBACK_PAYLOAD = "obs-rollback";
const OBS_PANIC_PAYLOAD = "obs-panic";

final readonly & map<string[]> OBS_ALLOWED_TAG_KEYS = {
    "event_total": ["module", "protocol", "type", "server.address", "server.port", "destination.template",
        "destination.kind", "consumer.group", "destination.partition", "event.stage", "event.outcome",
        "event.outcome_reason", "handler.name", "event.type", "event.backfill"],
    "event_bytes_transferred_total": ["module", "protocol", "type", "server.address", "server.port",
        "destination.template", "destination.kind", "direction"],
    "event_internal_operation_duration_seconds": ["module", "protocol", "type", "server.address", "server.port",
        "destination.template", "destination.kind", "operation.type", "error.type"],
    "event_inprogress": ["module", "protocol", "type", "server.address", "server.port", "destination.template",
        "destination.kind", "consumer.group", "destination.partition", "inprogress.kind"],
    "event_links_active": ["module", "protocol", "type", "server.address", "server.port", "destination.template",
        "link.kind"]
};

// Tags whose values are unbounded: spans only
final readonly & string[] OBS_EVENT_SCOPED_TAGS = ["event.id", "event.correlation_id", "event.size",
    "event.created", "event.redelivery_count", "event.batch_size", "destination.name"];

final readonly & map<string> OBS_SERVER_TAGS = {
    "module": "ibm.ibmmq",
    "protocol": "ibmmq",
    "server.address": "localhost",
    "server.port": "1414"
};

isolated int obsAutoReceived = 0;
isolated int obsAckReceived = 0;
isolated int obsTxReceived = 0;
isolated boolean obsRolledBack = false;
isolated int obsUnacknowledgedReceived = 0;
isolated int obsFailingHandled = 0;
isolated string[] obsClientGetIds = [];
isolated string[] obsOnErrorMessages = [];
isolated string[] obsSettlementErrors = [];

function obsMetricValue(string name, map<string> tags) returns float {
    float total = 0;
    foreach observe:Metric metric in observe:getAllMetrics() {
        if metric.name != name || !obsHasTags(metric.tags, tags) {
            continue;
        }
        int|float value = metric.value;
        total += value is int ? <float>value : value;
    }
    return total;
}

function obsHasMetric(string name, map<string> tags) returns boolean {
    foreach observe:Metric metric in observe:getAllMetrics() {
        if metric.name == name && obsHasTags(metric.tags, tags) {
            return true;
        }
    }
    return false;
}

function obsHasTags(map<string> actual, map<string> expected) returns boolean {
    foreach [string, string] [key, value] in expected.entries() {
        if actual[key] != value {
            return false;
        }
    }
    return true;
}

function obsEvents(string 'type, string destination, string stage, string outcome, string reason = "none")
        returns int {
    map<string> tags = {
        "type": 'type,
        "destination.template": destination,
        "destination.kind": "queue",
        "event.stage": stage,
        "event.outcome": outcome,
        "event.outcome_reason": reason
    };
    foreach [string, string] [key, value] in OBS_SERVER_TAGS.entries() {
        tags[key] = value;
    }
    return <int>obsMetricValue("event_total", tags);
}

function obsInflight(string 'type, string destination) returns float => obsMetricValue("event_inprogress", {
    "type": 'type,
    "destination.template": destination,
    "inprogress.kind": "inflight"
});

function obsLinksActive(string 'type) returns float => obsMetricValue("event_links_active", {
    "module": "ibm.ibmmq",
    "type": 'type,
    "server.address": "localhost",
    "server.port": "1414",
    "link.kind": "connection"
});

function obsBytes(string destination, string direction) returns float =>
    obsMetricValue("event_bytes_transferred_total", {"destination.template": destination, "direction": direction});

// Polls the condition every 100 ms for up to the given number of seconds
function obsWaitUntil(function () returns boolean condition, decimal timeoutSeconds = 60) returns boolean {
    int attempts = <int>(timeoutSeconds * 10);
    foreach int i in 0 ..< attempts {
        if condition() {
            return true;
        }
        runtime:sleep(0.1);
    }
    return condition();
}

function obsQueueManager() returns QueueManager|error => new (
    name = "QM1", host = "localhost", channel = "DEV.APP.SVRCONN", userID = "app", password = "password"
);

// Removes what a killed earlier run left on the test's queues
function obsDrainQueues() returns error? {
    QueueManager queueManager = check obsQueueManager();
    foreach string queueName in [OBS_CLIENT_QUEUE, OBS_AUTO_QUEUE, OBS_ACK_QUEUE, OBS_TX_QUEUE, OBS_ERR_QUEUE] {
        Queue queue = check queueManager.accessQueue(queueName, MQOO_INPUT_AS_Q_DEF);
        Message? leftover = check queue->get();
        while leftover is Message {
            leftover = check queue->get();
        }
        check queue->close();
    }
    check queueManager.disconnect();
}

@test:Config {groups: [OBS_GROUP]}
function testObservedClientPutAndGet() returns error? {
    check obsDrainQueues();
    float linksBefore = obsLinksActive("client");
    int publishedBefore = obsEvents("client", OBS_CLIENT_QUEUE, "published", "success");
    int receivedBefore = obsEvents("client", OBS_CLIENT_QUEUE, "received", "success");
    int acceptedBefore = obsEvents("client", OBS_CLIENT_QUEUE, "settled", "accepted");
    float inflightBefore = obsInflight("client", OBS_CLIENT_QUEUE);

    QueueManager queueManager = check obsQueueManager();
    test:assertEquals(obsLinksActive("client"), linksBefore + 1.0, "the connection is not counted as a link");
    Queue queue = check queueManager.accessQueue(OBS_CLIENT_QUEUE, MQOO_OUTPUT | MQOO_INPUT_AS_Q_DEF | MQOO_BROWSE);
    foreach int i in 1 ... 3 {
        check queue->put({payload: string `obs-client-${i}`.toBytes()});
    }
    test:assertEquals(obsEvents("client", OBS_CLIENT_QUEUE, "published", "success"), publishedBefore + 3);
    test:assertTrue(obsBytes(OBS_CLIENT_QUEUE, "outbound") > 0.0, "no outbound bytes counted");

    // A browse leaves the message on the queue: received, not settled
    Message? browsed = check queue->get(options = MQGMO_BROWSE_FIRST);
    test:assertTrue(browsed is Message);
    test:assertEquals(obsEvents("client", OBS_CLIENT_QUEUE, "received", "success"), receivedBefore + 1);
    test:assertEquals(obsEvents("client", OBS_CLIENT_QUEUE, "settled", "accepted"), acceptedBefore);

    // A get outside syncpoint takes the message: settled on delivery
    Message? taken = check queue->get();
    test:assertTrue(taken is Message);
    test:assertEquals(obsEvents("client", OBS_CLIENT_QUEUE, "settled", "accepted"), acceptedBefore + 1);

    // Gets under syncpoint wait in the connection's unit of work, which the disconnect commits
    Message[] gotMessages = [];
    foreach int i in 1 ... 2 {
        Message? message = check queue->get(options = MQGMO_SYNCPOINT);
        test:assertTrue(message is Message);
        if message is Message {
            gotMessages.push(message);
        }
    }
    // The ids of the messages this test got, so the span test counts only the gets made here
    foreach Message? got in [browsed, taken, ...gotMessages] {
        byte[]? messageId = got?.messageId;
        if messageId is byte[] {
            lock {
                obsClientGetIds.push(messageId.toBase16());
            }
        }
    }
    test:assertEquals(obsInflight("client", OBS_CLIENT_QUEUE), inflightBefore + 2.0);
    test:assertEquals(obsEvents("client", OBS_CLIENT_QUEUE, "settled", "accepted"), acceptedBefore + 1);
    // No message left: nothing is received
    Message? none = check queue->get();
    test:assertTrue(none is ());
    test:assertEquals(obsEvents("client", OBS_CLIENT_QUEUE, "received", "success"), receivedBefore + 4);
    test:assertTrue(obsBytes(OBS_CLIENT_QUEUE, "inbound") > 0.0, "no inbound bytes counted");

    check queue->close();
    check queueManager.disconnect();
    test:assertEquals(obsEvents("client", OBS_CLIENT_QUEUE, "settled", "accepted"), acceptedBefore + 3);
    test:assertEquals(obsInflight("client", OBS_CLIENT_QUEUE), inflightBefore);
    test:assertEquals(obsLinksActive("client"), linksBefore, "the disconnected link is still counted");
}

// The JMS connection a topic's send opens is a link of its own, closed by the topic's close or, for a topic left
// open, by the queue manager's disconnect
@test:Config {groups: [OBS_GROUP]}
function testTopicSendLinkIsClosed() returns error? {
    float linksBefore = obsLinksActive("client");
    QueueManager queueManager = check obsQueueManager();
    Topic closedTopic = check queueManager.accessTopic("DEV.TOPIC.2", "DEV.TOPIC.2", OPEN_AS_PUBLICATION,
            MQOO_OUTPUT);
    Topic openTopic = check queueManager.accessTopic("DEV.TOPIC.2", "DEV.TOPIC.2", OPEN_AS_PUBLICATION,
            MQOO_OUTPUT);
    check closedTopic->send({payload: "obs-topic-closed".toBytes()});
    check openTopic->send({payload: "obs-topic-open".toBytes()});
    test:assertEquals(obsLinksActive("client"), linksBefore + 3.0,
            "the queue manager's connection and the JMS connections of send are not all counted");
    check closedTopic->close();
    test:assertEquals(obsLinksActive("client"), linksBefore + 2.0, "the closed topic's JMS link is still counted");
    check queueManager.disconnect();
    test:assertEquals(obsLinksActive("client"), linksBefore, "a JMS link is still counted after the disconnect");
}

@test:Config {groups: [OBS_GROUP]}
function testObservedPutFailure() returns error? {
    QueueManager queueManager = check obsQueueManager();
    // Opened for input only, so the put is refused by the queue manager, which shows the link is up
    Queue queue = check queueManager.accessQueue(OBS_CLIENT_QUEUE, MQOO_INPUT_AS_Q_DEF);
    int failedBefore = obsEvents("client", OBS_CLIENT_QUEUE, "published", "failure");
    float linksBefore = obsLinksActive("client");
    Error? result = queue->put({payload: "obs-refused".toBytes()});
    test:assertTrue(result is Error);
    test:assertEquals(obsEvents("client", OBS_CLIENT_QUEUE, "published", "failure"), failedBefore + 1);
    test:assertEquals(obsLinksActive("client"), linksBefore);
    check queue->close();
    check queueManager.disconnect();
}

@test:Config {groups: [OBS_GROUP], dependsOn: [testObservedClientPutAndGet]}
function testObservedListener() returns error? {
    float linksBefore = obsLinksActive("listener");
    Listener obsListener = check new ({
        name: "QM1", host: "localhost", channel: "DEV.APP.SVRCONN", userID: "app", password: "password"
    });
    test:assertEquals(obsLinksActive("listener"), linksBefore + 1.0, "the listener's connection is not counted");

    Service autoService = @ServiceConfig {
        queueName: OBS_AUTO_QUEUE,
        pollingInterval: 0.5,
        receiveTimeout: 0.5
    } service object {
        remote function onMessage(Message message) returns error? {
            _ = check string:fromBytes(message.payload);
            lock {
                obsAutoReceived += 1;
            }
        }
    };
    Service ackService = @ServiceConfig {
        queueName: OBS_ACK_QUEUE,
        sessionAckMode: CLIENT_ACKNOWLEDGE,
        pollingInterval: 0.5,
        receiveTimeout: 0.5
    } service object {
        remote function onMessage(Message message, Caller caller) returns error? {
            int received;
            lock {
                obsAckReceived += 1;
                received = obsAckReceived;
            }
            // The third acknowledge acknowledges every message the session consumed
            if received == 3 {
                Error? result = caller->acknowledge(message);
                if result is Error {
                    lock {
                        obsSettlementErrors.push(result.message());
                    }
                }
            }
        }
    };
    Service txService = @ServiceConfig {
        queueName: OBS_TX_QUEUE,
        sessionAckMode: SESSION_TRANSACTED,
        pollingInterval: 0.5,
        receiveTimeout: 0.5
    } service object {
        remote function onMessage(Message message, Caller caller) returns error? {
            string payload = check string:fromBytes(message.payload);
            boolean rollBack = false;
            lock {
                obsTxReceived += 1;
            }
            lock {
                if payload == OBS_ROLLBACK_PAYLOAD && !obsRolledBack {
                    obsRolledBack = true;
                    rollBack = true;
                }
            }
            Error? result;
            if rollBack {
                result = caller->'rollback();
            } else {
                result = caller->'commit();
            }
            if result is Error {
                lock {
                    obsSettlementErrors.push(result.message());
                }
            }
        }
    };
    check obsListener.attach(autoService);
    check obsListener.attach(ackService);
    check obsListener.attach(txService);
    check obsListener.'start();

    QueueManager queueManager = check obsQueueManager();
    foreach string queueName in [OBS_AUTO_QUEUE, OBS_ACK_QUEUE, OBS_TX_QUEUE] {
        Queue queue = check queueManager.accessQueue(queueName, MQOO_OUTPUT);
        foreach int i in 1 ... 3 {
            string payload = queueName == OBS_TX_QUEUE && i == 2 ? OBS_ROLLBACK_PAYLOAD : string `obs-${i}`;
            check queue->put({payload: payload.toBytes()});
        }
        check queue->close();
    }
    check queueManager.disconnect();

    // The rolled-back message is delivered again
    test:assertTrue(obsWaitUntil(function() returns boolean {
        int auto;
        int acknowledged;
        int transacted;
        lock {
            auto = obsAutoReceived;
        }
        lock {
            acknowledged = obsAckReceived;
        }
        lock {
            transacted = obsTxReceived;
        }
        return auto == 3 && acknowledged == 3 && transacted == 4;
    }), "the services did not receive every message");
    test:assertTrue(obsWaitUntil(() => obsEvents("listener", OBS_TX_QUEUE, "settled", "accepted") == 3
        && obsEvents("listener", OBS_ACK_QUEUE, "settled", "accepted") == 3), "the messages were not settled");
    lock {
        test:assertEquals(obsSettlementErrors.length(), 0, obsSettlementErrors.toString());
    }

    test:assertEquals(obsEvents("listener", OBS_AUTO_QUEUE, "received", "success"), 3);
    test:assertEquals(obsEvents("listener", OBS_ACK_QUEUE, "received", "success"), 3);
    test:assertEquals(obsEvents("listener", OBS_TX_QUEUE, "received", "success"), 4);
    // Acknowledged when the session received them
    test:assertEquals(obsEvents("listener", OBS_AUTO_QUEUE, "settled", "accepted"), 3);
    test:assertEquals(obsEvents("listener", OBS_TX_QUEUE, "settled", "released"), 1);
    test:assertEquals(obsMetricValue("event_total", {
        "type": "listener", "destination.template": OBS_ACK_QUEUE, "event.stage": "settled",
        "handler.name": "onMessage", "consumer.group": "none", "destination.partition": "none"
    }), 3.0);
    foreach string queueName in [OBS_AUTO_QUEUE, OBS_ACK_QUEUE, OBS_TX_QUEUE] {
        test:assertEquals(obsInflight("listener", queueName), 0.0, "messages still in flight on " + queueName);
        test:assertTrue(obsBytes(queueName, "inbound") > 0.0, "no inbound bytes counted on " + queueName);
        test:assertTrue(obsHasMetric("event_internal_operation_duration_seconds", {
            "destination.template": queueName, "operation.type": "poll", "error.type": "none"
        }), "no poll duration recorded on " + queueName);
    }

    check obsListener.gracefulStop();
    test:assertEquals(obsLinksActive("listener"), linksBefore, "the stopped listener's link is still counted");
}

// A handler that returns an error or panics: the message is still received and settled, the runtime's metrics mark
// the run as failed and carry the connector's tags, and the panic reaches onError, whose run is tagged too
@test:Config {groups: [OBS_GROUP], dependsOn: [testObservedClientPutAndGet]}
function testObservedHandlerFailures() returns error? {
    Listener obsListener = check new ({
        name: "QM1", host: "localhost", channel: "DEV.APP.SVRCONN", userID: "app", password: "password"
    });
    Service failingService = @ServiceConfig {
        queueName: OBS_ERR_QUEUE,
        pollingInterval: 0.5,
        receiveTimeout: 0.5
    } service object {
        remote function onMessage(Message message) returns error? {
            string payload = check string:fromBytes(message.payload);
            lock {
                obsFailingHandled += 1;
            }
            if payload == OBS_PANIC_PAYLOAD {
                panic error("observability test handler panic");
            }
            return error("observability test handler error");
        }

        remote function onError(Error err) returns error? {
            lock {
                obsOnErrorMessages.push(err.message());
            }
        }
    };
    check obsListener.attach(failingService);
    check obsListener.'start();

    QueueManager queueManager = check obsQueueManager();
    Queue queue = check queueManager.accessQueue(OBS_ERR_QUEUE, MQOO_OUTPUT);
    check queue->put({payload: "obs-error".toBytes()});
    check queue->put({payload: OBS_PANIC_PAYLOAD.toBytes()});
    check queue->close();
    check queueManager.disconnect();

    test:assertTrue(obsWaitUntil(function() returns boolean {
        int handled;
        int onErrorRuns;
        lock {
            handled = obsFailingHandled;
        }
        lock {
            onErrorRuns = obsOnErrorMessages.length();
        }
        // The runtime records a handler run once it returns, after the body this test observes, so wait for the
        // recorded runs too
        return handled == 2 && onErrorRuns == 1 && obsHandlerRuns(OBS_ERR_QUEUE, "onMessage", true) == 2
            && obsHandlerRuns(OBS_ERR_QUEUE, "onError", false) == 1;
    }), "the handler and onError runs were not all recorded");
    check obsListener.gracefulStop();

    // Acknowledged on delivery, whatever the handler did
    test:assertEquals(obsEvents("listener", OBS_ERR_QUEUE, "received", "success"), 2);
    test:assertEquals(obsEvents("listener", OBS_ERR_QUEUE, "settled", "accepted"), 2);
    test:assertEquals(obsInflight("listener", OBS_ERR_QUEUE), 0.0);
    test:assertEquals(obsHandlerRuns(OBS_ERR_QUEUE, "onMessage", true), 2, "the failed handler runs are not counted");
    test:assertEquals(obsHandlerRuns(OBS_ERR_QUEUE, "onError", false), 1, "the onError run is not tagged");
}

// The requests_total count of a handler of a destination with the listener's tags, failed or not
function obsHandlerRuns(string destination, string handlerName, boolean failed) returns int {
    int total = 0;
    foreach observe:Metric metric in observe:getAllMetrics() {
        if metric.name == "requests_total" && obsHasTags(metric.tags, {
                    "module": "ibm.ibmmq",
                    "protocol": "ibmmq",
                    "type": "listener",
                    "destination.template": destination,
                    "src.function.name": handlerName
                }) && (metric.tags["error"] == "true") == failed {
            int|float value = metric.value;
            total += value is int ? value : <int>value;
        }
    }
    return total;
}

// A client-acknowledge message that is never acknowledged goes back to the queue when the listener stops
@test:Config {groups: [OBS_GROUP], dependsOn: [testObservedListener]}
function testUnsettledMessagesAreReleasedOnStop() returns error? {
    int releasedBefore = obsEvents("listener", OBS_ACK_QUEUE, "settled", "released");
    Listener obsListener = check new ({
        name: "QM1", host: "localhost", channel: "DEV.APP.SVRCONN", userID: "app", password: "password"
    });
    Service ackService = @ServiceConfig {
        queueName: OBS_ACK_QUEUE,
        sessionAckMode: CLIENT_ACKNOWLEDGE,
        pollingInterval: 0.5,
        receiveTimeout: 0.5
    } service object {
        remote function onMessage(Message message) returns error? {
            _ = check string:fromBytes(message.payload);
            lock {
                obsUnacknowledgedReceived += 1;
            }
        }
    };
    check obsListener.attach(ackService);
    check obsListener.'start();
    QueueManager queueManager = check obsQueueManager();
    Queue queue = check queueManager.accessQueue(OBS_ACK_QUEUE, MQOO_OUTPUT);
    check queue->put({payload: "obs-unacknowledged".toBytes()});
    check queue->close();
    check queueManager.disconnect();
    test:assertTrue(obsWaitUntil(function() returns boolean {
        lock {
            return obsUnacknowledgedReceived == 1;
        }
    }), "the service did not receive the message");
    test:assertEquals(obsInflight("listener", OBS_ACK_QUEUE), 1.0);
    check obsListener.gracefulStop();
    test:assertEquals(obsEvents("listener", OBS_ACK_QUEUE, "settled", "released"), releasedBefore + 1);
    test:assertEquals(obsInflight("listener", OBS_ACK_QUEUE), 0.0);
    // Leave the queue empty for the next run
    check obsDrainQueues();
}

@test:Config {groups: [OBS_GROUP], dependsOn: [testObservedListener]}
function testEventMetricsCarryOnlyDesignTags() {
    int checked = 0;
    foreach observe:Metric metric in observe:getAllMetrics() {
        if !metric.name.startsWith("event_") {
            continue;
        }
        string[]? allowed = OBS_ALLOWED_TAG_KEYS[metric.name];
        if allowed is () {
            test:assertFail("unexpected metric " + metric.name);
        }
        test:assertEquals(metric.tags.keys().sort(), allowed.clone().sort(), "tags of " + metric.name);
        foreach string key in OBS_EVENT_SCOPED_TAGS {
            test:assertFalse(metric.tags.hasKey(key), key + " on " + metric.name);
        }
        // The TLS tests reach a second queue manager, so only the connector's identity is the same everywhere
        test:assertEquals(metric.tags["module"], "ibm.ibmmq");
        test:assertEquals(metric.tags["protocol"], "ibmmq");
        test:assertEquals(metric.tags["server.address"], "localhost");
        checked += 1;
    }
    test:assertTrue(checked > 0);
}

// The runtime's own metrics of the client calls and handler runs carry the connector's tags
@test:Config {groups: [OBS_GROUP], dependsOn: [testObservedListener]}
function testRuntimeMetricsCarryConnectorTags() {
    // The listener test waits for the handlers' bodies; the runtime counts a run after its body returns
    test:assertTrue(obsWaitUntil(() => obsHandlerRuns(OBS_AUTO_QUEUE, "onMessage", false) == 3, 30),
            "the AUTO handler runs were not all counted");
    int handlerRuns = 0;
    int clientCalls = 0;
    foreach observe:Metric metric in observe:getAllMetrics() {
        if metric.name != "requests_total" || metric.tags["module"] != "ibm.ibmmq" {
            continue;
        }
        test:assertEquals(metric.tags["protocol"], "ibmmq");
        test:assertTrue(metric.tags.hasKey("host"), "no host on " + metric.tags.toString());
        test:assertTrue(metric.tags.hasKey("destination.template"));
        foreach string key in OBS_EVENT_SCOPED_TAGS {
            test:assertFalse(metric.tags.hasKey(key), key + " on requests_total");
        }
        int|float value = metric.value;
        if metric.tags["type"] == "listener" && metric.tags["destination.template"] == OBS_AUTO_QUEUE {
            handlerRuns += value is int ? value : <int>value;
        }
        if metric.tags["type"] == "client" && metric.tags["destination.template"] == OBS_CLIENT_QUEUE {
            clientCalls += value is int ? value : <int>value;
        }
    }
    test:assertEquals(handlerRuns, 3, "requests_total does not count every handler run");
    test:assertTrue(clientCalls > 0, "no tagged client call");
}

// The mock tracer keeps spans per service: the runtime files a test function's client calls under "Ballerina" and
// names the services of this package ballerinax_ibm.ibmmq_svc_<N>, so the spans of this test are collected from
// every name and picked out by their tags.
function obsSpans() returns mockextension:Span[] {
    mockextension:Span[] spans = [];
    string[] names = ["Ballerina"];
    foreach int i in 0 ..< 200 {
        names.push(string `ballerinax_ibm.ibmmq_svc_${i}`);
    }
    foreach string name in names {
        foreach mockextension:Span span in mockextension:getFinishedSpans(name) {
            if span.tags["module"] == "ibm.ibmmq" || span.tags["destination.name"] is string {
                spans.push(span);
            }
        }
    }
    return spans;
}

function obsSpansOf(mockextension:Span[] spans, string destination, string operationSuffix)
        returns mockextension:Span[] =>
    spans.filter(span => span.tags["destination.name"] == destination
        && span.operationName.endsWith(operationSuffix));

// Each message is called on its own thread, so every handler span, not only the first, gets the connector's
// observer context and carries the message's tags. The mock tracer does not propagate a trace context, so that the
// handler span is the child of its put is checked against a real tracer (see the native IbmMqSpanTracingTest and the
// Jaeger verification); here each handler span is matched to the put of the same message by its id.
@test:Config {groups: [OBS_GROUP, OBS_SPAN_GROUP], dependsOn: [testObservedListener]}
function testEveryHandlerSpanCarriesItsMessage() {
    // The listener test waits for the handlers' bodies; the runtime finishes a handler span after its body returns
    test:assertTrue(obsWaitUntil(() => obsSpansOf(obsSpans(), OBS_AUTO_QUEUE, "onMessage").length() == 3, 30),
            "the AUTO handler spans did not all finish");
    mockextension:Span[] spans = obsSpans();
    mockextension:Span[] puts = obsSpansOf(spans, OBS_AUTO_QUEUE, ":put");
    mockextension:Span[] handlers = obsSpansOf(spans, OBS_AUTO_QUEUE, "onMessage");
    test:assertEquals(puts.length(), 3, "put spans: " + spans.map(span => span.operationName).toString());
    test:assertEquals(handlers.length(), 3, "handler spans: " + spans.map(span => span.operationName).toString());
    // Each put has exactly one handler span of its message: a missing or repeated id fails
    string[] putIds = puts.map(put => put.tags["event.id"] ?: "").sort();
    string[] handlerIds = handlers.map(handler => handler.tags["event.id"] ?: "").sort();
    test:assertEquals(handlerIds, putIds, "the handler spans do not name the messages put, once each");
    foreach mockextension:Span handler in handlers {
        map<string> tags = handler.tags;
        test:assertTrue(obsHasTags(tags, OBS_SERVER_TAGS), "server tags of " + tags.toString());
        test:assertEquals(tags["type"], "listener");
        test:assertEquals(tags["destination.kind"], "queue");
        test:assertEquals(tags["handler.name"], "onMessage");
        test:assertEquals(tags["event.type"], "message");
        test:assertTrue(tags.hasKey("event.size"), "no event.size on a handler span");
        test:assertTrue(tags.hasKey("event.created"), "no event.created on a handler span");
        test:assertEquals(tags["event.redelivery_count"], "0");
    }
    foreach mockextension:Span put in puts {
        test:assertTrue(put.tags.hasKey("event.id"), "no event.id on a put span");
        test:assertEquals(put.tags["type"], "client");
        test:assertEquals(put.tags["destination.template"], OBS_AUTO_QUEUE);
    }
}

@test:Config {groups: [OBS_GROUP, OBS_SPAN_GROUP], dependsOn: [testObservedListener]}
function testSettlementSpans() {
    // A settlement is counted before its call returns and the runtime finishes its span, so wait for the spans
    test:assertTrue(obsWaitUntil(function() returns boolean {
        mockextension:Span[] finished = obsSpans();
        return obsSpansOf(finished, OBS_ACK_QUEUE, ":acknowledge").length() == 1
            && obsSpansOf(finished, OBS_TX_QUEUE, ":commit").length() == 3
            && obsSpansOf(finished, OBS_TX_QUEUE, ":rollback").length() == 1
            // The redelivered handler commits in its body, so its span finishes after its commit span
            && obsSpansOf(finished, OBS_TX_QUEUE, "onMessage")
                .filter(span => span.tags["event.redelivery_count"] == "1").length() == 1;
    }, 30), "the settlement spans did not all finish");
    mockextension:Span[] spans = obsSpans();
    mockextension:Span[] acknowledges = obsSpansOf(spans, OBS_ACK_QUEUE, ":acknowledge");
    test:assertEquals(acknowledges.length(), 1);
    test:assertEquals(acknowledges[0].tags["event.stage"], "settled");
    test:assertEquals(acknowledges[0].tags["event.outcome"], "accepted");
    test:assertEquals(acknowledges[0].tags["event.batch_size"], "3");

    mockextension:Span[] commits = obsSpansOf(spans, OBS_TX_QUEUE, ":commit");
    mockextension:Span[] rollbacks = obsSpansOf(spans, OBS_TX_QUEUE, ":rollback");
    test:assertEquals(commits.length(), 3);
    test:assertEquals(rollbacks.length(), 1);
    foreach mockextension:Span commitSpan in commits {
        test:assertEquals(commitSpan.tags["event.stage"], "settled");
        test:assertEquals(commitSpan.tags["event.outcome"], "committed");
        test:assertEquals(commitSpan.tags["event.batch_size"], "1");
    }
    test:assertEquals(rollbacks[0].tags["event.outcome"], "rolled_back");
    // The redelivered message counts its earlier delivery
    mockextension:Span[] redelivered = obsSpansOf(spans, OBS_TX_QUEUE, "onMessage")
        .filter(span => span.tags["event.redelivery_count"] == "1");
    test:assertEquals(redelivered.length(), 1);
}

@test:Config {groups: [OBS_GROUP, OBS_SPAN_GROUP], dependsOn: [testObservedHandlerFailures]}
function testFailedHandlerSpans() {
    // The runtime finishes a handler span after it counts the run, so wait for the spans
    test:assertTrue(obsWaitUntil(function() returns boolean {
        mockextension:Span[] finished = obsSpans();
        return obsSpansOf(finished, OBS_ERR_QUEUE, "onMessage").length() == 2
            && obsSpansOf(finished, OBS_ERR_QUEUE, "onError").length() == 1;
    }, 30), "the failed handler spans did not all finish");
    mockextension:Span[] spans = obsSpans();
    mockextension:Span[] handlers = obsSpansOf(spans, OBS_ERR_QUEUE, "onMessage");
    test:assertEquals(handlers.length(), 2);
    foreach mockextension:Span handler in handlers {
        test:assertEquals(handler.tags["error"], "true", "a failed handler span is not marked as an error");
        test:assertEquals(handler.tags["handler.name"], "onMessage");
        test:assertTrue(handler.tags.hasKey("event.id"), "no event.id on a failed handler span");
    }
    mockextension:Span[] onErrorRuns = obsSpansOf(spans, OBS_ERR_QUEUE, "onError");
    test:assertEquals(onErrorRuns.length(), 1);
    test:assertEquals(onErrorRuns[0].tags["handler.name"], "onError");
    test:assertEquals(onErrorRuns[0].tags["module"], "ibm.ibmmq");
    test:assertEquals(onErrorRuns[0].tags["type"], "listener");
}

@test:Config {groups: [OBS_GROUP, OBS_SPAN_GROUP], dependsOn: [testObservedClientPutAndGet]}
function testGetSpans() {
    string[] ownIds;
    lock {
        ownIds = obsClientGetIds.clone();
    }
    // Only the gets this run made: a drain of a message an earlier run left behind has another id
    mockextension:Span[] gets = obsSpansOf(obsSpans(), OBS_CLIENT_QUEUE, ":get")
        .filter(span => ownIds.indexOf(span.tags["event.id"] ?: "") != ());
    // A browse, a get and two gets under syncpoint returned a message
    test:assertEquals(gets.length(), 4);
    foreach mockextension:Span getSpan in gets {
        test:assertTrue(getSpan.tags.hasKey("event.size"));
        test:assertTrue(getSpan.tags.hasKey("event.redelivery_count"));
        test:assertEquals(getSpan.tags["destination.kind"], "queue");
    }
}
