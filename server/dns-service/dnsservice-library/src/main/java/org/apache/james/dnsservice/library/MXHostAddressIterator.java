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

import static com.google.common.base.Preconditions.checkNotNull;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import org.apache.james.dnsservice.api.DNSService;
import org.apache.mailet.HostAddress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;

/**
 *
 *
 */
@SuppressWarnings("deprecation")
public class MXHostAddressIterator implements Iterator<HostAddress> {
    private static final Logger LOGGER = LoggerFactory.getLogger(MXHostAddressIterator.class);
    public static final boolean SMTP_ONLY = false;
    private static final Pattern HOST_NAME = Pattern.compile("[\\p{L}\\p{M}\\p{N}._-]+");
    private static final int MAX_PORT = 65535;

    // Most preferred first: trying more of them only delays the outcome of the delivery
    private static final int MAX_MX_HOSTS = 10;
    private static final int MAX_ADDRESSES_PER_MX_HOST = 10;

    public static final boolean SKIP_LOCAL_INTERFACE_ADDRESSES = true;

    /**
     * Host names coming from MX records are not parsed as host:port: the default port of the protocol is used.
     *
     * Only the first 10 hosts are resolved, and only the first 10 addresses of each of them are used.
     */
    public static MXHostAddressIterator forMxRecords(Iterator<String> mxRecords, DNSService dns, boolean useSingleIP, boolean smtps) {
        return forMxRecords(mxRecords, dns, useSingleIP, smtps, SKIP_LOCAL_INTERFACE_ADDRESSES);
    }

    /**
     * @param skipLocalInterfaceAddresses whether MX addresses bound to a local interface are skipped as looping back to
     *                                    this server. Loopback and wildcard addresses are always skipped.
     */
    public static MXHostAddressIterator forMxRecords(Iterator<String> mxRecords, DNSService dns, boolean useSingleIP, boolean smtps,
                                                     boolean skipLocalInterfaceAddresses) {
        return new MXHostAddressIterator(mxRecords, dns, useSingleIP, smtps, true, skipLocalInterfaceAddresses);
    }

    private final Iterator<HostAddress> addresses;
    private final boolean resolvesOnlyToThisServer;

    public MXHostAddressIterator(Iterator<String> hosts, DNSService dns, boolean useSingleIP) {
        this(hosts, dns, useSingleIP, SMTP_ONLY);
    }

    public MXHostAddressIterator(Iterator<String> hosts, DNSService dns, boolean useSingleIP, boolean smtps) {
        this(hosts, dns, useSingleIP, smtps, false, false);
    }

    private MXHostAddressIterator(Iterator<String> hosts, DNSService dns, boolean useSingleIP, boolean smtps, boolean mxRecords,
                                  boolean skipLocalInterfaceAddresses) {
        checkNotNull(hosts, "Hosts is null");
        checkNotNull(dns, "Dns is null");
        final List<HostAddress> hAddresses = Lists.newArrayList();
        boolean skippedThisServer = false;
        int resolvedHosts = 0;

        while (hosts.hasNext() && !(mxRecords && resolvedHosts >= MAX_MX_HOSTS)) {
            String nextHostname = hosts.next();

            Map.Entry<String, Optional<String>> hostAndPort;
            if (mxRecords) {
                if (!HOST_NAME.matcher(nextHostname).matches()) {
                    LOGGER.warn("Ignoring MX record {} as it is not a host name", nextHostname);
                    continue;
                }
                hostAndPort = Maps.immutableEntry(nextHostname, Optional.empty());
            } else {
                hostAndPort = extractHostAndPort(nextHostname);
                if (hostAndPort.getValue().isPresent() && !isValidPort(hostAndPort.getValue().get())) {
                    LOGGER.error("Ignoring host {} as its port is invalid", nextHostname);
                    continue;
                }
            }

            resolvedHosts++;
            try {
                final Collection<InetAddress> addrs;
                if (useSingleIP) {
                    addrs = ImmutableList.of(dns.getByName(hostAndPort.getKey()));
                } else {
                    addrs = dns.getAllByName(hostAndPort.getKey());
                }
                for (InetAddress addr : Iterables.limit(addrs, mxRecords ? MAX_ADDRESSES_PER_MX_HOST : Integer.MAX_VALUE)) {
                    if (mxRecords && isThisServer(addr, skipLocalInterfaceAddresses)) {
                        // Like Postfix "mail for X loops back to myself": delivering there would make the mail loop
                        LOGGER.warn("Ignoring {} for {} as it loops back to this server", addr.getHostAddress(), hostAndPort.getKey());
                        skippedThisServer = true;
                        continue;
                    }
                    if (smtps) {
                        hAddresses.add(new HostAddress(hostAndPort.getKey(),
                            "smtps://" + addr.getHostAddress() + ":" + hostAndPort.getValue().orElse("465")));
                    }
                    hAddresses.add(new HostAddress(hostAndPort.getKey(),
                        "smtp://" + addr.getHostAddress() + ":" + hostAndPort.getValue().orElse("25")));
                }
            } catch (UnknownHostException uhe) {
                // this should never happen, since we just got
                // this host from mxHosts, which should have
                // already done this check.
                String logBuffer = "Couldn't resolve IP address for discovered host " + hostAndPort.getKey() + ".";
                LOGGER.error(logBuffer);
            }
        }
        addresses = hAddresses.iterator();
        resolvesOnlyToThisServer = skippedThisServer && hAddresses.isEmpty();
    }

    /**
     * @return true when the MX records were all skipped as they resolve to this server
     */
    public boolean resolvesOnlyToThisServer() {
        return resolvesOnlyToThisServer;
    }

    /**
     * Gateways are configured by the administrator and may be local on purpose: only addresses obtained from MX
     * records are checked. Loopback and wildcard addresses are always skipped. When enabled, any address bound to a
     * local interface is skipped too, a link-local one included; a link-local address of another host is kept.
     */
    private static boolean isThisServer(InetAddress address, boolean skipLocalInterfaceAddresses) {
        return address.isLoopbackAddress()
            || address.isAnyLocalAddress()
            || (skipLocalInterfaceAddresses && isLocalInterface(address));
    }

    // The usual loop: an MX resolving to the public or LAN address of this host
    private static boolean isLocalInterface(InetAddress address) {
        try {
            return NetworkInterface.getByInetAddress(address) != null;
        } catch (SocketException e) {
            return false;
        }
    }

    private static ImmutableMap.Entry<String, Optional<String>> extractHostAndPort(String nextHostname) {
        final String hostname;
        final Optional<String> port;

        int idx = nextHostname.indexOf(':');
        if (idx > 0) {
            port = Optional.of(nextHostname.substring(idx + 1));
            hostname = nextHostname.substring(0, idx);
        } else {
            hostname = nextHostname;
            port = Optional.empty();
        }
        return Maps.immutableEntry(hostname, port);
    }

    private static boolean isValidPort(String port) {
        if (port.isEmpty() || port.length() > 5 || !port.chars().allMatch(Character::isDigit)) {
            return false;
        }
        int value = Integer.parseInt(port);
        return value >= 1 && value <= MAX_PORT;
    }

    @Override
    public boolean hasNext() {
        return addresses.hasNext();
    }

    @Override
    public HostAddress next() {
        return addresses.next();
    }

    @Override
    public void remove() {
        throw new UnsupportedOperationException("remove not supported by this iterator");
    }
}
