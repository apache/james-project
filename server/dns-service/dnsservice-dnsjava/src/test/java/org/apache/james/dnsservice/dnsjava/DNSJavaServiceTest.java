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
package org.apache.james.dnsservice.dnsjava;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Fail.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URL;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.server.core.configuration.FileConfigurationProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xbill.DNS.AAAARecord;
import org.xbill.DNS.ARecord;
import org.xbill.DNS.Cache;
import org.xbill.DNS.DClass;
import org.xbill.DNS.DNSSEC;
import org.xbill.DNS.Flags;
import org.xbill.DNS.Lookup;
import org.xbill.DNS.Message;
import org.xbill.DNS.Name;
import org.xbill.DNS.PTRRecord;
import org.xbill.DNS.RRSIGRecord;
import org.xbill.DNS.Rcode;
import org.xbill.DNS.Record;
import org.xbill.DNS.Resolver;
import org.xbill.DNS.ReverseMap;
import org.xbill.DNS.Section;
import org.xbill.DNS.SimpleResolver;
import org.xbill.DNS.Type;
import org.xbill.DNS.Zone;

import com.google.common.io.Resources;

class DNSJavaServiceTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(DNSJavaServiceTest.class);

    private TestableDNSServer dnsServer;
    private static final byte[] DNS_SERVER_CONFIG = ("<dnsserver>" +
            "<autodiscover>true</autodiscover>" +
            "<authoritative>false</authoritative>" +
            "</dnsserver>").getBytes();

    private Cache defaultCache;
    private Resolver defaultResolver;
    private List<Name> defaultSearchPaths;

    private Cache mockedCache;

    @BeforeEach
    void setUp() throws Exception {
        dnsServer = new TestableDNSServer();

        dnsServer.configure(FileConfigurationProvider.getConfig(new ByteArrayInputStream(DNS_SERVER_CONFIG)));
        dnsServer.init();

        defaultCache = Lookup.getDefaultCache(DClass.IN);
        defaultResolver = Lookup.getDefaultResolver();
        defaultSearchPaths = Lookup.getDefaultSearchPath();
        Lookup.setDefaultCache(null, DClass.IN);
        Lookup.setDefaultResolver(null);
        Lookup.setDefaultSearchPath(new Name[]{});

        dnsServer.setResolver(null);
        mockedCache = mock(Cache.class);
        when(mockedCache.getDClass()).thenReturn(DClass.IN);
    }

    @AfterEach
    void tearDown() {
        dnsServer.setCache(null);
        dnsServer = null;
        Lookup.setDefaultCache(defaultCache, DClass.IN);
        Lookup.setDefaultResolver(defaultResolver);
        Lookup.setDefaultSearchPath(defaultSearchPaths);
    }

    @Test
    void testNoMX() throws Exception {
        doAnswer(new ZoneCacheLookupRecordsAnswer(loadZone("dnstest.com.")))
                .when(mockedCache).lookupRecords(any(Name.class), anyInt(), anyInt());
        dnsServer.setCache(mockedCache);

        // a.setSearchPath(new String[] { "searchdomain.com." });
        Collection<String> records = dnsServer.findMXRecords("nomx.dnstest.com.");
        assertThat(records.size()).isEqualTo(1);
        assertThat(records.iterator().next()).isEqualTo("nomx.dnstest.com.");
    }

    @Test
    void testBadMX() throws Exception {
        doAnswer(new ZoneCacheLookupRecordsAnswer(loadZone("dnstest.com.")))
                .when(mockedCache).lookupRecords(any(Name.class), anyInt(), anyInt());
        dnsServer.setCache(mockedCache);

        // a.setSearchPath(new String[] { "searchdomain.com." });
        Collection<String> records = dnsServer.findMXRecords("badmx.dnstest.com.");
        assertThat(records.size()).isEqualTo(1);
        assertThat(records.iterator().next()).isEqualTo("badhost.dnstest.com.");
        // Iterator<HostAddress> it =
        // dnsServer.getSMTPHostAddresses("badmx.dnstest.com.");
        // assertFalse(it.hasNext());
    }

    @Test
    void testINARecords() throws Exception {
        doAnswer(new ZoneCacheLookupRecordsAnswer(loadZone("pippo.com.")))
                .when(mockedCache).lookupRecords(any(Name.class), anyInt(), anyInt());
        dnsServer.setCache(mockedCache);

        // dnsServer.setLookupper(new ZoneLookupper(z));
        Collection<String> records = dnsServer.findMXRecords("www.pippo.com.");
        assertThat(records.size()).isEqualTo(1);
        assertThat(records.iterator().next()).isEqualTo("pippo.com.inbound.mxlogic.net.");
    }

    @Test
    void testMXCatches() throws Exception {
        doAnswer(new ZoneCacheLookupRecordsAnswer(loadZone("test-zone.com.")))
                .when(mockedCache).lookupRecords(any(Name.class), anyInt(), anyInt());
        dnsServer.setCache(mockedCache);

        // dnsServer.setLookupper(new ZoneLookupper(z));
        Collection<String> res = dnsServer.findMXRecords("test-zone.com.");
        try {
            res.add("");
            fail("MX Collection should not be modifiable");
        } catch (UnsupportedOperationException e) {
            LOGGER.info("Ignored error", e);
        }
        assertThat(res.size()).isEqualTo(1);
        assertThat(res.iterator().next()).isEqualTo("mail.test-zone.com.");
    }

    /**
     * Test for JAMES-1251
     */
    @Test
    void testTwoMXSamePrio() throws Exception {
        doAnswer(new ZoneCacheLookupRecordsAnswer(loadZone("two-mx.sameprio.")))
                .when(mockedCache).lookupRecords(any(Name.class), anyInt(), anyInt());
        dnsServer.setCache(mockedCache);

        // a.setSearchPath(new String[] { "searchdomain.com." });
        Collection<String> records = dnsServer.findMXRecords("two-mx.sameprio.");
        assertThat(records.size()).isEqualTo(2);
        assertThat(records.contains("mx1.two-mx.sameprio.")).isTrue();
        assertThat(records.contains("mx2.two-mx.sameprio.")).isTrue();
    }

    @Test
    void testThreeMX() throws Exception {
        doAnswer(new ZoneCacheLookupRecordsAnswer(loadZone("three-mx.bar.")))
                .when(mockedCache).lookupRecords(any(Name.class), anyInt(), anyInt());
        dnsServer.setCache(mockedCache);

        // a.setSearchPath(new String[] { "searchdomain.com." });
        ArrayList<String> records = new ArrayList<>(dnsServer.findMXRecords("three-mx.bar."));
        assertThat(records.size()).isEqualTo(3);
        assertThat(records.contains("mx1.three-mx.bar.")).isTrue();
        assertThat(records.contains("mx2.three-mx.bar.")).isTrue();
        assertThat(records.get(2)).isEqualTo("mx3.three-mx.bar.");

    }

    /**
     * Test for JAMES-1251
     */
    @Test
    void testTwoMXDifferentPrio() throws Exception {
        doAnswer(new ZoneCacheLookupRecordsAnswer(loadZone("two-mx.differentprio.")))
                .when(mockedCache).lookupRecords(any(Name.class), anyInt(), anyInt());
        dnsServer.setCache(mockedCache);
        // a.setSearchPath(new String[] { "searchdomain.com." });
        Collection<String> records = dnsServer.findMXRecords("two-mx.differentprio.");
        assertThat(records.size()).isEqualTo(2);
        assertThat(records.contains("mx1.two-mx.differentprio.")).isTrue();
        assertThat(records.contains("mx2.two-mx.differentprio.")).isTrue();

    }

    /**
     * Test for JAMES-1251
     */
    @Test
    void testOneMX() throws Exception {
        doAnswer(new ZoneCacheLookupRecordsAnswer(loadZone("one-mx.bar.")))
                .when(mockedCache).lookupRecords(any(Name.class), anyInt(), anyInt());
        dnsServer.setCache(mockedCache);

        // a.setSearchPath(new String[] { "searchdomain.com." });
        Collection<String> records = dnsServer.findMXRecords("one-mx.bar.");
        assertThat(records.size()).isEqualTo(1);
        assertThat(records.contains("mx1.one-mx.bar.")).isTrue();
    }

    @Test
    void testFindMXRecordsShouldReturnFallbackAddressWhenNoMX() throws Exception {
        doAnswer(new ZoneCacheLookupRecordsAnswer(loadZone("dnstest.com.")))
                .when(mockedCache).lookupRecords(any(Name.class), anyInt(), anyInt());
        dnsServer.setCache(mockedCache);

        Collection<String> records = dnsServer.findMXRecords("nomx.dnstest.com.");
        assertThat(records).containsExactly("nomx.dnstest.com.");
    }

    @Test
    void testFindMXRecordsShouldReturnEmptyCollectionWhenNoMXAndUnknownHost() throws Exception {
        doAnswer(new ZoneCacheLookupRecordsAnswer(loadZone("dnstest.com.")))
                .when(mockedCache).lookupRecords(any(Name.class), anyInt(), anyInt());
        dnsServer.setCache(mockedCache);

        Collection<String> records = dnsServer.findMXRecords("nonexistent.dnstest.com.");
        assertThat(records).isEmpty();
    }

    @Test
    void testFindMXRecordsShouldNotExecuteFallbackWhenTemporaryResolutionExceptionThrown() {
        dnsServer.setCache(mockedCache);
        when(mockedCache.lookupRecords(any(Name.class), anyInt(), anyInt()))
                .thenThrow(new IllegalStateException("Simulated DNS failure"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> dnsServer.findMXRecords("dnstest.com."))
                .isInstanceOf(org.apache.james.dnsservice.api.TemporaryResolutionException.class);
    }

    @Test
    void findMXRecordsShouldThrowTemporaryResolutionExceptionUponCnameSignatureWithoutCname() throws Exception {
        Name name = Name.fromString("dnstest.com.");
        dnsServer.setCache(new Cache());
        dnsServer.setResolver(answeringResolver(signatureOnly(name, Type.CNAME)));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> dnsServer.findMXRecords("dnstest.com."))
                .isInstanceOf(org.apache.james.dnsservice.api.TemporaryResolutionException.class);
    }

    @Test
    void findMXRecordsShouldThrowTemporaryResolutionExceptionUponDnameSignatureWithoutDname() throws Exception {
        dnsServer.setCache(new Cache());
        dnsServer.setResolver(answeringResolver(signatureOnly(Name.fromString("com."), Type.DNAME)));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> dnsServer.findMXRecords("dnstest.com."))
                .isInstanceOf(org.apache.james.dnsservice.api.TemporaryResolutionException.class);
    }

    @Test
    void getConfirmedHostNameShouldReturnTheNameResolvingBackToTheAddress() throws Exception {
        dnsServer.setCache(new Cache());
        dnsServer.setResolver(resolver(
            ptr("192.0.2.1", "mx.sender.tld."),
            new ARecord(Name.fromString("mx.sender.tld."), DClass.IN, 300, InetAddress.getByName("192.0.2.1"))));

        assertThat(dnsServer.getConfirmedHostName(InetAddress.getByName("192.0.2.1"))).contains("mx.sender.tld.");
    }

    @Test
    void getConfirmedHostNameShouldSupportIPv6() throws Exception {
        dnsServer.setCache(new Cache());
        dnsServer.setResolver(resolver(
            ptr("2001:db8::1", "mx.sender.tld."),
            new AAAARecord(Name.fromString("mx.sender.tld."), DClass.IN, 300, InetAddress.getByName("2001:db8::1"))));

        assertThat(dnsServer.getConfirmedHostName(InetAddress.getByName("2001:db8::1"))).contains("mx.sender.tld.");
    }

    @Test
    void getConfirmedHostNameShouldBeEmptyWhenTheNameBelongsToAnotherAddress() throws Exception {
        dnsServer.setCache(new Cache());
        dnsServer.setResolver(resolver(
            ptr("192.0.2.1", "mx.victim.tld."),
            new ARecord(Name.fromString("mx.victim.tld."), DClass.IN, 300, InetAddress.getByName("198.51.100.1"))));

        assertThat(dnsServer.getConfirmedHostName(InetAddress.getByName("192.0.2.1"))).isEmpty();
    }

    @Test
    void getConfirmedHostNameShouldSkipTheNamesThatDoNotResolveBackToTheAddress() throws Exception {
        dnsServer.setCache(new Cache());
        // The order of the records in the answer is not guaranteed: only one of the names is confirmed
        dnsServer.setResolver(resolver(
            ptr("192.0.2.1", "a.sender.tld."),
            ptr("192.0.2.1", "mx.sender.tld."),
            ptr("192.0.2.1", "z.sender.tld."),
            new ARecord(Name.fromString("mx.sender.tld."), DClass.IN, 300, InetAddress.getByName("192.0.2.1"))));

        assertThat(dnsServer.getConfirmedHostName(InetAddress.getByName("192.0.2.1"))).contains("mx.sender.tld.");
    }

    @Test
    void getConfirmedHostNameShouldBoundTheNumberOfNamesLookedUp() throws Exception {
        dnsServer.setCache(new Cache());
        Record[] names = new Record[50];
        for (int i = 0; i < names.length; i++) {
            names[i] = ptr("192.0.2.1", "mx" + i + ".sender.tld.");
        }
        Resolver delegate = resolver(names);
        AtomicInteger addressLookups = new AtomicInteger();
        dnsServer.setResolver(new SimpleResolver() {
            @Override
            public CompletionStage<Message> sendAsync(Message query, Executor executor) {
                if (query.getQuestion().getType() == Type.A) {
                    addressLookups.incrementAndGet();
                }
                return delegate.sendAsync(query, executor);
            }
        });

        assertThat(dnsServer.getConfirmedHostName(InetAddress.getByName("192.0.2.1"))).isEmpty();
        assertThat(addressLookups).hasValue(5);
    }

    @Test
    void getConfirmedHostNameShouldBeEmptyWhenNxDomain() throws Exception {
        dnsServer.setCache(new Cache());
        dnsServer.setResolver(resolver());

        assertThat(dnsServer.getConfirmedHostName(InetAddress.getByName("192.0.2.1"))).isEmpty();
    }

    @Test
    void getConfirmedHostNameShouldStopWaitingForTheDnsWhenInterrupted() throws Exception {
        dnsServer.setCache(new Cache());
        CountDownLatch querySent = new CountDownLatch(1);
        dnsServer.setResolver(new SimpleResolver() {
            @Override
            public CompletionStage<Message> sendAsync(Message query, Executor executor) {
                querySent.countDown();
                return new CompletableFuture<>();
            }
        });
        InetAddress address = InetAddress.getByName("192.0.2.1");
        Thread thread = Thread.ofPlatform().start(() -> dnsServer.getConfirmedHostName(address));
        querySent.await();

        thread.interrupt();

        // Well before the 10 seconds timeout of the resolver
        assertThat(thread.join(Duration.ofSeconds(5))).isTrue();
    }

    private static Record ptr(String ip, String hostName) throws Exception {
        return new PTRRecord(ReverseMap.fromAddress(InetAddress.getByName(ip)), DClass.IN, 300, Name.fromString(hostName));
    }

    private static Resolver resolver(Record... zone) throws UnknownHostException {
        return new SimpleResolver() {
            @Override
            public CompletionStage<Message> sendAsync(Message query, Executor executor) {
                Record question = query.getQuestion();
                Message response = new Message(query.getHeader().getID());
                response.getHeader().setFlag(Flags.QR);
                response.addRecord(question, Section.QUESTION);
                Arrays.stream(zone)
                    .filter(dnsRecord -> dnsRecord.getName().equals(question.getName()) && dnsRecord.getType() == question.getType())
                    .forEach(dnsRecord -> response.addRecord(dnsRecord, Section.ANSWER));
                if (response.getSection(Section.ANSWER).isEmpty()) {
                    response.getHeader().setRcode(Rcode.NXDOMAIN);
                }
                return CompletableFuture.completedFuture(response);
            }
        };
    }

    private static Record signatureOnly(Name owner, int coveredType) {
        return new RRSIGRecord(owner, DClass.IN, 300, coveredType, DNSSEC.Algorithm.RSASHA256, 300,
            Instant.now().plus(Duration.ofHours(1)), Instant.now(), 1, Name.root, new byte[] {1, 2, 3});
    }

    private static Resolver answeringResolver(Record answer) throws UnknownHostException {
        return new SimpleResolver() {
            @Override
            public CompletionStage<Message> sendAsync(Message query, Executor executor) {
                Message response = new Message(query.getHeader().getID());
                response.getHeader().setFlag(Flags.QR);
                response.addRecord(query.getQuestion(), Section.QUESTION);
                response.addRecord(answer, Section.ANSWER);
                return CompletableFuture.completedFuture(response);
            }
        };
    }

    @Test
    void testFindMXRecordsShouldReturnUnmodifiableCollection() throws Exception {
        doAnswer(new ZoneCacheLookupRecordsAnswer(loadZone("dnstest.com.")))
                .when(mockedCache).lookupRecords(any(Name.class), anyInt(), anyInt());
        dnsServer.setCache(mockedCache);

        Collection<String> records = dnsServer.findMXRecords("dnstest.com.");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> records.add("evil.host.com."))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    /*
     * public void testCNAMEasMXrecords() throws Exception { // Zone z =
     * loadZone("brandilyncollins.com."); dnsServer.setResolver(null);
     * dnsServer.setCache(new ZoneCache("brandilyncollins.com.")); //
     * dnsServer.setLookupper(new ZoneLookupper(z)); //Iterator<HostAddress>
     * records = dnsServer.getSMTPHostAddresses("brandilyncollins.com.");
     * //assertEquals(true, records.hasNext()); }
     */

    private static Zone loadZone(String zoneName) throws IOException {
        String zoneFilename = zoneName + "zone";
        URL zoneResource = Resources.getResource(DNSJavaServiceTest.class, zoneFilename);
        assertThat(zoneResource).withFailMessage("test resource for zone could not be loaded: " + zoneFilename).isNotNull();
        return new Zone(Name.fromString(zoneName), zoneResource.getFile());
    }

    private final class TestableDNSServer extends DNSJavaService {

        public TestableDNSServer() {
            super(new RecordingMetricFactory());
        }

        public void setResolver(Resolver r) {
            resolver = r;
        }

        public void setCache(Cache c) {
            cache = c;
        }
    }
}
