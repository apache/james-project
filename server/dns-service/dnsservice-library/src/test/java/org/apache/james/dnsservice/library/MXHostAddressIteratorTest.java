/****************************************************************
 * Licensed to the Apache Software Foundation (ASF) under one   *
 * or more contributor license agreements.  See the NOTICE file *
 * distributed with this work for additional information        *
 * regarding copyright ownership.  The ASF licenses this file   *
 * to you under the Apache License, Version 2.0 (the            *
 * "License"); you may not use this file except in compliance   *
 * with the License.  You may obtain a copy of the License at   *
 *                                                              *
 *   http://www.apache.org/licenses/LICENSE-2.0                 *
 *                                                              *
 * Unless required by applicable law or agreed to in writing,   *
 * software distributed under the License is distributed on an  *
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY       *
 * KIND, either express or implied.  See the License for the    *
 * specific language governing permissions and limitations      *
 * under the License.                                           *
 ****************************************************************/
package org.apache.james.dnsservice.library;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Arrays;
import java.util.Iterator;
import java.util.stream.IntStream;

import org.apache.james.dnsservice.api.DNSService;
import org.apache.james.dnsservice.api.InMemoryDNSService;
import org.apache.mailet.HostAddress;
import org.junit.jupiter.api.Test;
import org.opentest4j.TestAbortedException;

import com.google.common.collect.ImmutableList;
import com.google.common.net.InetAddresses;

public class MXHostAddressIteratorTest {
    /**
     * Test case for JAMES-1251
     */
    @Test
    void testIteratorContainMultipleMX() throws Exception {
        InetAddress address = InetAddress.getLocalHost();
        ImmutableList<String> mxs = ImmutableList.of(address.getHostAddress());
        ImmutableList<String> noTxtRecord = ImmutableList.of();
        ImmutableList<InetAddress> addresses = ImmutableList.of(address, address);
        DNSService dns = new InMemoryDNSService()
            .registerRecord("localhost", addresses, mxs, noTxtRecord)
            .registerRecord("localhost2", addresses, mxs, noTxtRecord);

        MXHostAddressIterator it = new MXHostAddressIterator(Arrays.asList("localhost", "localhost2").iterator(), dns, false);
        for (int i = 0; i < 4; i++) {
            assertThat(it.hasNext()).isTrue();
            assertThat(it.next()).isNotNull();
        }
        assertThat(it.hasNext()).isFalse();

        it = new MXHostAddressIterator(Arrays.asList("localhost", "localhost2").iterator(), dns, true);
        for (int i = 0; i < 2; i++) {
            assertThat(it.hasNext()).isTrue();
            assertThat(it.next()).isNotNull();
        }
        assertThat(it.hasNext()).isFalse();
    }

    @Test
    void testIteratorWithInvalidMX() {

        // See JAMES-1271
        MXHostAddressIterator it = new MXHostAddressIterator(Arrays.asList("localhost").iterator(), new InMemoryDNSService(), false);
        assertThat(it.hasNext()).isFalse();
    }

    @Test
    void mxRecordsShouldNotBeParsedAsHostAndPort() throws Exception {
        DNSService dns = new InMemoryDNSService()
            .registerRecord("mx.domain.tld", ImmutableList.of(InetAddress.getByName("192.0.2.1")), ImmutableList.of(), ImmutableList.of());

        assertThat(ImmutableList.copyOf(MXHostAddressIterator.forMxRecords(
                Arrays.asList("127.0.0.1:2525/.", "mx.domain.tld:2525", "mx.domain.tld").iterator(), dns, false, false)))
            .extracting(HostAddress::getHostName, HostAddress::getPort)
            .containsExactly(tuple("mx.domain.tld", 25));
    }

    @Test
    void mxRecordsResolvingToThisServerShouldBeIgnored() throws Exception {
        DNSService dns = new InMemoryDNSService()
            .registerRecord("loopback.domain.tld", ImmutableList.of(InetAddress.getByName("127.0.0.1")), ImmutableList.of(), ImmutableList.of())
            .registerRecord("loopback6.domain.tld", ImmutableList.of(InetAddress.getByName("::1")), ImmutableList.of(), ImmutableList.of())
            .registerRecord("wildcard.domain.tld", ImmutableList.of(InetAddress.getByName("0.0.0.0")), ImmutableList.of(), ImmutableList.of())
            .registerRecord("mx.domain.tld", ImmutableList.of(InetAddress.getByName("192.0.2.1")), ImmutableList.of(), ImmutableList.of());

        assertThat(ImmutableList.copyOf(MXHostAddressIterator.forMxRecords(
                Arrays.asList("loopback.domain.tld", "loopback6.domain.tld", "wildcard.domain.tld", "mx.domain.tld").iterator(),
                dns, false, false)))
            .extracting(HostAddress::getHostName)
            .containsExactly("mx.domain.tld");
    }

    private static InetAddress localInterfaceAddress() throws Exception {
        return NetworkInterface.networkInterfaces()
            .flatMap(NetworkInterface::inetAddresses)
            .filter(address -> !address.isLoopbackAddress() && !address.isLinkLocalAddress())
            .findFirst()
            .orElseThrow(() -> new TestAbortedException("No non loopback local address"));
    }

    @Test
    void mxRecordsResolvingToALocalInterfaceShouldBeIgnoredByDefault() throws Exception {
        DNSService dns = new InMemoryDNSService()
            .registerRecord("self.domain.tld", ImmutableList.of(localInterfaceAddress()), ImmutableList.of(), ImmutableList.of());

        MXHostAddressIterator iterator = MXHostAddressIterator.forMxRecords(Arrays.asList("self.domain.tld").iterator(), dns, false, false);

        assertThat(iterator.hasNext()).isFalse();
        assertThat(iterator.resolvesOnlyToThisServer()).isTrue();
    }

    @Test
    void mxRecordsResolvingToALocalInterfaceShouldBeKeptWhenNotSkipped() throws Exception {
        DNSService dns = new InMemoryDNSService()
            .registerRecord("self.domain.tld", ImmutableList.of(localInterfaceAddress()), ImmutableList.of(), ImmutableList.of());

        assertThat(ImmutableList.copyOf(MXHostAddressIterator.forMxRecords(Arrays.asList("self.domain.tld").iterator(), dns, false, false, false)))
            .extracting(HostAddress::getHostName)
            .containsExactly("self.domain.tld");
    }

    @Test
    void loopbackAndWildcardMxRecordsShouldBeIgnoredEvenWhenLocalInterfacesAreNotSkipped() throws Exception {
        DNSService dns = new InMemoryDNSService()
            .registerRecord("loopback.domain.tld", ImmutableList.of(InetAddress.getByName("127.0.0.1")), ImmutableList.of(), ImmutableList.of())
            .registerRecord("wildcard.domain.tld", ImmutableList.of(InetAddress.getByName("0.0.0.0")), ImmutableList.of(), ImmutableList.of());

        MXHostAddressIterator iterator = MXHostAddressIterator.forMxRecords(Arrays.asList("loopback.domain.tld", "wildcard.domain.tld").iterator(),
            dns, false, false, false);

        assertThat(iterator.hasNext()).isFalse();
        assertThat(iterator.resolvesOnlyToThisServer()).isTrue();
    }

    @Test
    void linkLocalMxRecordsShouldBeKept() throws Exception {
        DNSService dns = new InMemoryDNSService()
            .registerRecord("linklocal.domain.tld", ImmutableList.of(InetAddress.getByName("169.254.1.1")), ImmutableList.of(), ImmutableList.of());

        assertThat(ImmutableList.copyOf(MXHostAddressIterator.forMxRecords(Arrays.asList("linklocal.domain.tld").iterator(), dns, false, false)))
            .extracting(HostAddress::getHostName)
            .containsExactly("linklocal.domain.tld");
    }

    @Test
    void resolvesOnlyToThisServerShouldBeTrueWhenEveryMxRecordIsSkipped() throws Exception {
        DNSService dns = new InMemoryDNSService()
            .registerRecord("loopback.domain.tld", ImmutableList.of(InetAddress.getByName("127.0.0.1")), ImmutableList.of(), ImmutableList.of())
            .registerRecord("mx.domain.tld", ImmutableList.of(InetAddress.getByName("192.0.2.1")), ImmutableList.of(), ImmutableList.of());

        assertThat(MXHostAddressIterator.forMxRecords(Arrays.asList("loopback.domain.tld").iterator(), dns, false, false).resolvesOnlyToThisServer())
            .isTrue();
        assertThat(MXHostAddressIterator.forMxRecords(Arrays.asList("loopback.domain.tld", "mx.domain.tld").iterator(), dns, false, false).resolvesOnlyToThisServer())
            .isFalse();
        assertThat(MXHostAddressIterator.forMxRecords(Arrays.asList("unknown.domain.tld").iterator(), dns, false, false).resolvesOnlyToThisServer())
            .isFalse();
    }

    @Test
    void onlyTheFirstMxHostsShouldBeResolved() throws Exception {
        ImmutableList<String> hosts = hosts(20);
        Iterator<String> mxRecords = hosts.iterator();

        assertThat(ImmutableList.copyOf(MXHostAddressIterator.forMxRecords(mxRecords, dnsResolving(hosts), false, false)))
            .extracting(HostAddress::getHostName)
            .containsExactlyElementsOf(hosts.subList(0, 10));
        assertThat(ImmutableList.copyOf(mxRecords)).isEqualTo(hosts.subList(10, 20));
    }

    @Test
    void onlyTheFirstAddressesOfAnMxHostShouldBeUsed() throws Exception {
        ImmutableList<InetAddress> addresses = IntStream.rangeClosed(1, 20)
            .mapToObj(i -> InetAddresses.forString("192.0.2." + i))
            .collect(ImmutableList.toImmutableList());
        DNSService dns = new InMemoryDNSService()
            .registerRecord("mx1.domain.tld", addresses, ImmutableList.of(), ImmutableList.of())
            .registerRecord("mx2.domain.tld", addresses.subList(0, 1), ImmutableList.of(), ImmutableList.of());

        assertThat(ImmutableList.copyOf(MXHostAddressIterator.forMxRecords(Arrays.asList("mx1.domain.tld", "mx2.domain.tld").iterator(), dns, false, false)))
            .extracting(HostAddress::getHostName)
            .hasSize(11)
            .endsWith("mx1.domain.tld", "mx2.domain.tld");
    }

    @Test
    void everyGatewayShouldBeResolved() throws Exception {
        ImmutableList<String> hosts = hosts(20);

        assertThat(ImmutableList.copyOf(new MXHostAddressIterator(hosts.iterator(), dnsResolving(hosts), false)))
            .extracting(HostAddress::getHostName)
            .containsExactlyElementsOf(hosts);
    }

    private static ImmutableList<String> hosts(int count) {
        return IntStream.rangeClosed(1, count)
            .mapToObj(i -> "mx" + i + ".domain.tld")
            .collect(ImmutableList.toImmutableList());
    }

    private static InMemoryDNSService dnsResolving(ImmutableList<String> hosts) {
        InMemoryDNSService dns = new InMemoryDNSService();
        hosts.forEach(host -> dns.registerRecord(host, ImmutableList.of(InetAddresses.forString("192.0.2.1")), ImmutableList.of(), ImmutableList.of()));
        return dns;
    }

    @Test
    void gatewaysMayBeThisServer() throws Exception {
        DNSService dns = new InMemoryDNSService()
            .registerRecord("relay.domain.tld", ImmutableList.of(InetAddress.getByName("127.0.0.1")), ImmutableList.of(), ImmutableList.of());

        assertThat(ImmutableList.copyOf(new MXHostAddressIterator(Arrays.asList("relay.domain.tld").iterator(), dns, false)))
            .extracting(HostAddress::getHostName)
            .containsExactly("relay.domain.tld");
    }

    @Test
    void gatewaysShouldBeParsedAsHostAndPort() throws Exception {
        DNSService dns = new InMemoryDNSService()
            .registerRecord("relay.domain.tld", ImmutableList.of(InetAddress.getByName("127.0.0.1")), ImmutableList.of(), ImmutableList.of());

        assertThat(ImmutableList.copyOf(new MXHostAddressIterator(
                Arrays.asList("relay.domain.tld:2525", "relay.domain.tld:99999", "relay.domain.tld:2525/.").iterator(), dns, false)))
            .extracting(HostAddress::getHostName, HostAddress::getPort)
            .containsExactly(tuple("relay.domain.tld", 2525));
    }
}
