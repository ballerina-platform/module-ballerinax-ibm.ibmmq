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

import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.metrics.Counter;
import io.ballerina.runtime.observability.metrics.DefaultMetricRegistry;
import io.ballerina.runtime.observability.metrics.Gauge;
import io.ballerina.runtime.observability.metrics.Metric;
import io.ballerina.runtime.observability.metrics.MetricId;
import io.ballerina.runtime.observability.metrics.MetricRegistry;
import io.ballerina.runtime.observability.metrics.PolledGauge;
import io.ballerina.runtime.observability.metrics.Snapshot;
import io.ballerina.runtime.observability.metrics.StatisticConfig;
import io.ballerina.runtime.observability.metrics.Tag;
import io.ballerina.runtime.observability.metrics.spi.MetricProvider;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.ToDoubleFunction;

/**
 * Test support: a metric registry that keeps its values in memory, so tests read the {@code event_*} metrics the
 * connector records, and stand-ins for Ballerina objects and JMS interfaces.
 */
final class ObservabilityTestSupport {

    private static boolean registryInstalled;

    private ObservabilityTestSupport() {
    }

    /**
     * Turns metrics on with an in-memory registry. The runtime lets the default registry be set once per JVM, so it
     * is installed once and every metric is removed here.
     */
    static synchronized void enableMetrics() {
        if (!registryInstalled) {
            DefaultMetricRegistry.setInstance(new MetricRegistry(new RecordingProvider()));
            registryInstalled = true;
        }
        for (Metric metric : DefaultMetricRegistry.getInstance().getAllMetrics()) {
            if (metric instanceof Counter counter) {
                DefaultMetricRegistry.getInstance().unregister(counter);
            } else if (metric instanceof Gauge gauge) {
                DefaultMetricRegistry.getInstance().unregister(gauge);
            }
        }
        IbmMqMetricsUtil.setMetricsEnabledCheck(() -> true);
    }

    /**
     * Restores the runtime's own metrics setting.
     */
    static void disableMetrics() {
        IbmMqMetricsUtil.setMetricsEnabledCheck(ObserveUtils::isMetricsEnabled);
    }

    /**
     * The sum of the counters of a metric whose tags include every given tag.
     */
    static long counter(String name, Map<String, String> tags) {
        long total = 0;
        for (Metric metric : DefaultMetricRegistry.getInstance().getAllMetrics()) {
            if (metric instanceof Counter counter && matches(metric, name, tags)) {
                total += counter.getValue();
            }
        }
        return total;
    }

    /**
     * The sum of the gauges of a metric whose tags include every given tag.
     */
    static double gauge(String name, Map<String, String> tags) {
        double total = 0;
        for (Metric metric : DefaultMetricRegistry.getInstance().getAllMetrics()) {
            if (metric instanceof Gauge gauge && matches(metric, name, tags)) {
                total += gauge.getValue();
            }
        }
        return total;
    }

    /**
     * How many series of a metric exist whose tags include every given tag.
     */
    static int series(String name, Map<String, String> tags) {
        int total = 0;
        for (Metric metric : DefaultMetricRegistry.getInstance().getAllMetrics()) {
            if (matches(metric, name, tags)) {
                total++;
            }
        }
        return total;
    }

    /**
     * The tag keys of every series of a metric.
     */
    static java.util.Set<java.util.Set<String>> tagKeys(String name) {
        java.util.Set<java.util.Set<String>> keys = new java.util.HashSet<>();
        for (Metric metric : DefaultMetricRegistry.getInstance().getAllMetrics()) {
            if (metric.getId().getName().equals(name)) {
                java.util.Set<String> seriesKeys = new java.util.TreeSet<>();
                for (Tag tag : metric.getId().getTags()) {
                    seriesKeys.add(tag.getKey());
                }
                keys.add(seriesKeys);
            }
        }
        return keys;
    }

    static long settled(String outcome, String reason) {
        return counter(IbmMqObservabilityConstants.METRIC_EVENTS[0], Map.of(
                IbmMqObservabilityConstants.TAG_EVENT_STAGE, IbmMqObservabilityConstants.STAGE_SETTLED,
                IbmMqObservabilityConstants.TAG_EVENT_OUTCOME, outcome,
                IbmMqObservabilityConstants.TAG_EVENT_OUTCOME_REASON, reason));
    }

    static long stage(String stage, String outcome) {
        return counter(IbmMqObservabilityConstants.METRIC_EVENTS[0], Map.of(
                IbmMqObservabilityConstants.TAG_EVENT_STAGE, stage,
                IbmMqObservabilityConstants.TAG_EVENT_OUTCOME, outcome));
    }

    static double inflight() {
        return gauge(IbmMqObservabilityConstants.METRIC_INPROGRESS[0], Map.of(
                IbmMqObservabilityConstants.TAG_INPROGRESS_KIND, IbmMqObservabilityConstants.INPROGRESS_INFLIGHT));
    }

    static double linksActive() {
        return gauge(IbmMqObservabilityConstants.METRIC_LINKS_ACTIVE[0], Map.of());
    }

    private static boolean matches(Metric metric, String name, Map<String, String> tags) {
        if (!metric.getId().getName().equals(name)) {
            return false;
        }
        Map<String, String> metricTags = new HashMap<>();
        for (Tag tag : metric.getId().getTags()) {
            metricTags.put(tag.getKey(), tag.getValue());
        }
        for (Map.Entry<String, String> tag : tags.entrySet()) {
            if (!tag.getValue().equals(metricTags.get(tag.getKey()))) {
                return false;
            }
        }
        return true;
    }

    /**
     * A Ballerina object that keeps native data, as the connector's clients, listeners and Callers do.
     */
    static BObject nativeDataObject() {
        Map<String, Object> nativeData = new ConcurrentHashMap<>();
        return stub(BObject.class, (proxy, method, args) -> switch (method.getName()) {
            case "addNativeData" -> {
                nativeData.put((String) args[0], args[1]);
                yield null;
            }
            case "getNativeData" -> args != null && args.length == 1 ? nativeData.get((String) args[0]) : null;
            default -> defaultValue(method.getReturnType());
        });
    }

    /**
     * A stand-in for an interface: the handler answers the calls a test cares about.
     */
    static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(ObservabilityTestSupport.class.getClassLoader(),
                new Class<?>[]{type}, handler));
    }

    /**
     * The value a stubbed method returns when the test does not care: zero, false or null.
     */
    static Object defaultValue(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == double.class) {
            return 0.0;
        }
        if (type == float.class) {
            return 0.0f;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        return null;
    }

    private static final class RecordingProvider implements MetricProvider {

        @Override
        public String getName() {
            return "recording";
        }

        @Override
        public void init() {
        }

        @Override
        public Counter newCounter(MetricId metricId) {
            return new RecordingCounter(metricId);
        }

        @Override
        public Gauge newGauge(MetricId metricId, StatisticConfig... statisticConfigs) {
            return new RecordingGauge(metricId, statisticConfigs);
        }

        @Override
        public <T> PolledGauge newPolledGauge(MetricId metricId, T obj, ToDoubleFunction<T> toDoubleFunction) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class RecordingCounter implements Counter {

        private final MetricId id;
        private final AtomicLong value = new AtomicLong();

        RecordingCounter(MetricId id) {
            this.id = id;
        }

        @Override
        public MetricId getId() {
            return id;
        }

        @Override
        public void reset() {
            value.set(0);
        }

        @Override
        public void increment(long amount) {
            value.addAndGet(amount);
        }

        @Override
        public long getValue() {
            return value.get();
        }

        @Override
        public long getValueThenReset() {
            return value.getAndSet(0);
        }
    }

    private static final class RecordingGauge implements Gauge {

        private final MetricId id;
        private final StatisticConfig[] statisticConfigs;
        private double value;
        private long count;
        private double sum;

        RecordingGauge(MetricId id, StatisticConfig[] statisticConfigs) {
            this.id = id;
            this.statisticConfigs = statisticConfigs;
        }

        @Override
        public MetricId getId() {
            return id;
        }

        @Override
        public synchronized void increment(double amount) {
            setValue(value + amount);
        }

        @Override
        public synchronized void decrement(double amount) {
            setValue(value - amount);
        }

        @Override
        public synchronized void setValue(double newValue) {
            value = newValue;
            count++;
            sum += newValue;
        }

        @Override
        public synchronized double getValue() {
            return value;
        }

        @Override
        public synchronized long getCount() {
            return count;
        }

        @Override
        public synchronized double getSum() {
            return sum;
        }

        @Override
        public Snapshot[] getSnapshots() {
            return new Snapshot[0];
        }

        @Override
        public StatisticConfig[] getStatisticsConfig() {
            return statisticConfigs;
        }
    }
}
