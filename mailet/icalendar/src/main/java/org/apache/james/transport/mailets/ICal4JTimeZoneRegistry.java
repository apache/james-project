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

package org.apache.james.transport.mailets;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoField;
import java.time.temporal.Temporal;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import net.fortuna.ical4j.data.DefaultComponentFactorySupplier;
import net.fortuna.ical4j.model.ComponentFactory;
import net.fortuna.ical4j.model.ComponentList;
import net.fortuna.ical4j.model.Property;
import net.fortuna.ical4j.model.PropertyList;
import net.fortuna.ical4j.model.Recur;
import net.fortuna.ical4j.model.TimeZone;
import net.fortuna.ical4j.model.TimeZoneRegistry;
import net.fortuna.ical4j.model.TimeZoneRegistryImpl;
import net.fortuna.ical4j.model.component.Observance;
import net.fortuna.ical4j.model.component.VTimeZone;
import net.fortuna.ical4j.model.property.DtStart;
import net.fortuna.ical4j.model.property.RRule;
import net.fortuna.ical4j.model.property.TzId;

/**
 * Uses built-in rules for standard timezones to avoid exhausting the timezone ID pool.
 * Custom timezones keep the rules supplied in the calendar.
 *
 * ical4j takes an ID out of a JVM wide pool (1500 by default) for each registered custom timezone, and only gives it
 * back once the registry is garbage collected, not when it is cleared: the custom timezones are counted against a
 * budget ({@value #MAX_CUSTOM_TIMEZONES} by default) that registries may share, eg the calendars of a mail. A repeated
 * TZID is registered once, the first definition being kept, update or not. Neither budget is given back by
 * {@link #clear()}.
 *
 * Registering a custom timezone makes ical4j materialize all the occurrences of its recurrence rules, so their
 * cost is bounded first. Building the TimeZone of a VTIMEZONE with several STANDARD (or DAYLIGHT) observances
 * already expands them, before registration, whatever its TZID: parse with {@link #componentFactories()} so that
 * this cost is bounded too. One instance serves one calendar: the limit applies to all its timezones. A rule above
 * the limit throws an exception, which the ical4j parser reports as a ParserException.
 */
public class ICal4JTimeZoneRegistry implements TimeZoneRegistry {
    // Regular rules yield a handful of occurrences per year: this leaves room for hundreds of timezones starting in 1601
    private static final long MAX_OCCURRENCES_PER_CALENDAR = 100_000;
    // ical4j computes all the candidates of a recurrence period (eg a year) at once, even when consuming them lazily
    private static final long MAX_BY_RULE_COMBINATIONS = 1_000;
    // Observance#getLatestOnset expands the rules up to 10 years ahead
    private static final int HORIZON_IN_YEARS = 10;
    // Invitations carry one timezone per distinct TZID they use, often a single one
    public static final int MAX_CUSTOM_TIMEZONES = 20;

    private final TimeZoneRegistryImpl delegate = new TimeZoneRegistryImpl();
    private final Set<String> customTimezoneIds = new HashSet<>();
    private final AtomicInteger remainingCustomTimezones;
    private long remainingOccurrences = MAX_OCCURRENCES_PER_CALENDAR;

    public ICal4JTimeZoneRegistry() {
        this(newCustomTimezoneBudget());
    }

    /**
     * @param remainingCustomTimezones the custom timezones this registry may still register, shared with other registries
     */
    public ICal4JTimeZoneRegistry(AtomicInteger remainingCustomTimezones) {
        this.remainingCustomTimezones = remainingCustomTimezones;
    }

    public static AtomicInteger newCustomTimezoneBudget() {
        return new AtomicInteger(MAX_CUSTOM_TIMEZONES);
    }

    /**
     * @return the component factories to parse a calendar with, bounding the recurrence cost of its VTIMEZONEs
     */
    public List<ComponentFactory<?>> componentFactories() {
        List<ComponentFactory<?>> factories = new ArrayList<>(new DefaultComponentFactorySupplier().get());
        factories.replaceAll(factory -> factory instanceof VTimeZone.Factory ? new BoundedVTimeZoneFactory() : factory);
        return factories;
    }

    // Delegates rather than extends VTimeZone.Factory: its methods call each other virtually, an override calling super
    // would then re-enter itself until the stack overflows
    private class BoundedVTimeZoneFactory implements ComponentFactory<VTimeZone> {
        private final VTimeZone.Factory delegate = new VTimeZone.Factory();

        @Override
        public boolean supports(String name) {
            return delegate.supports(name);
        }

        @Override
        public VTimeZone createComponent() {
            return bounded(delegate.createComponent());
        }

        @Override
        public VTimeZone createComponent(PropertyList properties) {
            return bounded(delegate.createComponent(properties));
        }

        @Override
        public VTimeZone createComponent(PropertyList properties, ComponentList<?> subComponents) {
            return bounded(delegate.createComponent(properties, subComponents));
        }

        private VTimeZone bounded(VTimeZone vTimeZone) {
            assertRawOffsetCostIsBounded(vTimeZone);
            return vTimeZone;
        }
    }

    // Mirrors TimeZone#getRawOffset, run when building the TimeZone of any VTIMEZONE, before its registration: it
    // expands the observances of the STANDARD (or else DAYLIGHT) kind to find the latest one, unless there is only one
    private void assertRawOffsetCostIsBounded(VTimeZone timezone) {
        List<Observance> seasonalTimes = timezone.getComponents(Observance.STANDARD);
        if (seasonalTimes.isEmpty()) {
            seasonalTimes = timezone.getComponents(Observance.DAYLIGHT);
        }
        if (seasonalTimes.size() > 1) {
            assertRecurrenceCostIsBounded(timezoneId(timezone), seasonalTimes);
        }
    }

    @Override
    public void register(TimeZone timezone) {
        register(timezone, false);
    }

    @Override
    public void register(TimeZone timezone, boolean update) {
        try {
            TimeZoneRegistry.getGlobalZoneId(timezone.getID());
        } catch (DateTimeException e) {
            if (customTimezoneIds.contains(timezone.getID())) {
                return;
            }
            if (remainingCustomTimezones.getAndDecrement() <= 0) {
                throw new IllegalArgumentException("Too many custom timezones, " + timezone.getID() + " is not registered");
            }
            assertRecurrenceCostIsBounded(timezone.getID(), timezone.getVTimeZone().getObservances());
            delegate.register(timezone, update);
            customTimezoneIds.add(timezone.getID());
        }
    }

    private static String timezoneId(VTimeZone timezone) {
        return timezone.<TzId>getProperty(Property.TZID).map(TzId::getValue).orElse("without TZID");
    }

    private void assertRecurrenceCostIsBounded(String timezoneId, List<Observance> observances) {
        for (Observance observance : observances) {
            List<RRule<OffsetDateTime>> rrules = observance.getProperties(Property.RRULE);
            for (RRule<OffsetDateTime> rrule : rrules) {
                assertRecurrenceCostIsBounded(timezoneId, rrule.getRecur(), initialOnset(observance));
            }
        }
    }

    private void assertRecurrenceCostIsBounded(String timezoneId, Recur<OffsetDateTime> recur, OffsetDateTime seed) {
        if (byRuleCombinationsExceedLimit(recur)) {
            throw new IllegalArgumentException("Too many BY* combinations in a recurrence rule of timezone " + timezoneId);
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime end = (seed.isAfter(now) ? seed : now).plusYears(HORIZON_IN_YEARS);
        // limit() stops the lazy stream as soon as the budget is exceeded
        remainingOccurrences -= recur.getDatesAsStream(seed, seed, end, -1)
            .limit(remainingOccurrences + 1)
            .count();
        if (remainingOccurrences < 0) {
            throw new IllegalArgumentException("Too many recurrence occurrences in timezone " + timezoneId);
        }
    }

    private boolean byRuleCombinationsExceedLimit(Recur<?> recur) {
        long combinations = 1;
        for (List<?> byRule : List.of(recur.getMonthList(), recur.getWeekNoList(), recur.getYearDayList(), recur.getMonthDayList(),
                recur.getDayList(), recur.getHourList(), recur.getMinuteList(), recur.getSecondList())) {
            combinations *= Math.max(1, byRule.size());
            if (combinations > MAX_BY_RULE_COMBINATIONS) {
                return true;
            }
        }
        return false;
    }

    // Mirrors Observance#getLatestOnset, including its default when DTSTART is missing
    private OffsetDateTime initialOnset(Observance observance) {
        Optional<DtStart<Temporal>> dtStart = observance.getProperty(Property.DTSTART);
        return dtStart.map(DtStart::getDate)
            .map(ICal4JTimeZoneRegistry::asUtcOnset)
            .orElse(LocalDateTime.ofEpochSecond(0, 0, ZoneOffset.UTC).atOffset(ZoneOffset.UTC));
    }

    // A UTC DTSTART (eg 16010101T000000Z) is read as an Instant
    private static OffsetDateTime asUtcOnset(Temporal date) {
        if (date.isSupported(ChronoField.INSTANT_SECONDS)) {
            return Instant.from(date).atOffset(ZoneOffset.UTC);
        }
        if (date.isSupported(ChronoField.HOUR_OF_DAY)) {
            return LocalDateTime.from(date).atOffset(ZoneOffset.UTC);
        }
        return LocalDate.from(date).atStartOfDay().atOffset(ZoneOffset.UTC);
    }

    @Override
    public void clear() {
        delegate.clear();
        customTimezoneIds.clear();
    }

    @Override
    public TimeZone getTimeZone(String id) {
        return delegate.getTimeZone(id);
    }

    @Override
    public Map<String, ZoneRules> getZoneRules() {
        return delegate.getZoneRules();
    }

    @Override
    public ZoneId getZoneId(String tzId) {
        try {
            return delegate.getZoneId(tzId);
        } catch (DateTimeException e) {
            if (e.getMessage().contains("Unknown timezone identifier")) {
                return TimeZoneRegistry.getGlobalZoneId(tzId);
            }
            throw e;
        }
    }

    @Override
    public String getTzId(String zoneId) {
        return delegate.getTzId(zoneId);
    }
}
