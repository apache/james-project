/****************************************************************
 * Licensed to the Apache Software Foundation (ASF) under one   *
 * or more contributor license agreements.  See the NOTICE file *
 * distributed with this work for additional information        *
 * regarding copyright ownership.  The ASF licenses this file   *
 * to you under the Apache License, Version 2.0 (the            *
 * "License"); you may not use this file except in compliance   *
 * with the License.  You may obtain a copy of the License at   *
 *                                                              *
 * http://www.apache.org/licenses/LICENSE-2.0                   *
 *                                                              *
 * Unless required by applicable law or agreed to in writing,   *
 * software distributed under the License is distributed on an  *
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY       *
 * KIND, either express or implied.  See the License for the    *
 * specific language governing permissions and limitations      *
 * under the License.                                           *
 ****************************************************************/

package org.apache.james.backends.redis;

import static org.apache.james.backends.redis.DockerRedis.DEFAULT_PORT;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;

import org.apache.commons.configuration2.PropertiesConfiguration;
import org.apache.http.client.utils.URIBuilder;
import org.apache.james.server.core.filesystem.FileSystemImpl;
import org.apache.james.util.Runnables;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;

import com.github.fge.lambdas.Throwing;

import io.lettuce.core.cluster.RedisClusterClient;
import io.lettuce.core.cluster.SlotHash;
import io.lettuce.core.cluster.api.StatefulRedisClusterConnection;
import io.lettuce.core.cluster.api.sync.RedisAdvancedClusterCommands;
import reactor.core.publisher.Flux;

class RedisClusterFailoverTest {
    private static final Network NETWORK = Network.newNetwork();
    private static final List<GenericContainer> NODES = IntStream.rangeClosed(1, 6)
        .mapToObj(i -> RedisClusterExtension.redisContainerSupplier.apply("redis-failover" + i).withNetwork(NETWORK))
        .toList();
    private static final GenericContainer FIRST_MASTER = NODES.get(0);
    private static final List<GenericContainer> REPLICAS = NODES.subList(3, 6);
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration TOPOLOGY_REFRESH_PERIOD = Duration.ofSeconds(4);
    // Counted from the pause: the promotion, then the next periodic refresh, which waits COMMAND_TIMEOUT on the paused node
    private static final Duration RECOVERY_BOUND_AFTER_PAUSE = Duration.ofSeconds(15);

    private RedisClientFactory redisClientFactory;
    private StatefulRedisClusterConnection<String, String> connection;

    @BeforeAll
    static void startCluster() throws Exception {
        Runnables.runParallel(Flux.fromIterable(NODES).map(node -> (Runnable) node::start));
        String result = REPLICAS.get(2).execInContainer("sh", "-c",
            "echo 'yes' | redis-cli --cluster create " +
                "redis-failover1:6379 redis-failover2:6379 redis-failover3:6379 " +
                "redis-failover4:6379 redis-failover5:6379 redis-failover6:6379 " +
                "--cluster-replicas 1").getStdout();
        assertThat(result).contains("[OK] All 16384 slots covered.");
        Awaitility.await().atMost(Duration.ofMinutes(1))
            .untilAsserted(() -> assertThat(clusterInfo(FIRST_MASTER)).contains("cluster_state:ok"));
        Awaitility.await().atMost(Duration.ofMinutes(1))
            .untilAsserted(() -> assertThat(REPLICAS)
                .allSatisfy(replica -> assertThat(replica.execInContainer("redis-cli", "info", "replication").getStdout())
                    .contains("master_link_status:up")));
    }

    @AfterAll
    static void stopCluster() {
        Runnables.runParallel(Flux.fromIterable(NODES).map(node -> (Runnable) node::stop));
        NETWORK.close();
    }

    @BeforeEach
    void setUp() {
        PropertiesConfiguration properties = new PropertiesConfiguration();
        NODES.forEach(node -> properties.addProperty("redisURL", redisURI(node)));
        properties.addProperty("redis.topology", "cluster");
        properties.addProperty("redis.topologyRefreshPeriod", TOPOLOGY_REFRESH_PERIOD.toSeconds() + "s");
        ClusterRedisConfiguration configuration = ClusterRedisConfiguration.from(properties);
        redisClientFactory = new RedisClientFactory(FileSystemImpl.forTesting(), configuration);
        connection = ((RedisClusterClient) redisClientFactory.rawRedisClient()).connect();
    }

    @AfterEach
    void tearDown() {
        connection.close();
        redisClientFactory.close();
        unpauseIfPaused(FIRST_MASTER);
    }

    @Test
    void writesShouldSucceedAgainShortlyAfterAMasterIsPaused() throws Exception {
        String key = keyServedBy(FIRST_MASTER);
        RedisAdvancedClusterCommands<String, String> commands = connection.sync();
        commands.set(key, "value");

        pause(FIRST_MASTER);

        Awaitility.await()
            .ignoreExceptions()
            .atMost(RECOVERY_BOUND_AFTER_PAUSE)
            .untilAsserted(() -> assertThat(commands.set(key, "value2")).isEqualTo("OK"));
    }

    private String keyServedBy(GenericContainer master) throws Exception {
        String masterId = nodeId(master);
        return IntStream.range(0, 10_000)
            .mapToObj(i -> "key-" + i)
            .filter(candidate -> masterId.equals(connection.getPartitions().getPartitionBySlot(SlotHash.getSlot(candidate)).getNodeId()))
            .findFirst()
            .orElseThrow();
    }

    private static void pause(GenericContainer node) {
        node.getDockerClient().pauseContainerCmd(node.getContainerId()).exec();
    }

    private static void unpauseIfPaused(GenericContainer node) {
        if (Boolean.TRUE.equals(node.getDockerClient().inspectContainerCmd(node.getContainerId()).exec().getState().getPaused())) {
            node.getDockerClient().unpauseContainerCmd(node.getContainerId()).exec();
        }
    }

    private static String nodeId(GenericContainer node) throws Exception {
        return node.execInContainer("redis-cli", "cluster", "myid").getStdout().trim();
    }

    private static String clusterInfo(GenericContainer node) throws Exception {
        return node.execInContainer("redis-cli", "cluster", "info").getStdout();
    }

    private static String redisURI(GenericContainer node) {
        return Throwing.supplier(() -> new URIBuilder()
            .setScheme("redis")
            .setHost(node.getHost())
            .setPort(node.getMappedPort(DEFAULT_PORT))
            .setParameter("timeout", COMMAND_TIMEOUT.toSeconds() + "s")
            .build()).get().toString();
    }
}
