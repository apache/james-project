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
import java.time.Duration;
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
import java.util.stream.Stream;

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
import net.fortuna.ical4j.transform.recurrence.Frequency;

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
    // ical4j walks every period of a rule from its DTSTART, building all the candidates of a period (eg a year) at once.
    // Regular rules build a handful of candidates per year: this leaves room for tens of timezones starting in 1601
    private static final long MAX_EXPANDED_CANDIDATES_PER_CALENDAR = 100_000;
    private static final long MAX_CANDIDATES_PER_PERIOD = 1_000;
    private static final Map<Frequency, Duration> SHORTEST_UNIT = Map.of(
        Frequency.SECONDLY, Duration.ofSeconds(1),
        Frequency.MINUTELY, Duration.ofMinutes(1),
        Frequency.HOURLY, Duration.ofHours(1),
        Frequency.DAILY, Duration.ofDays(1),
        Frequency.WEEKLY, Duration.ofDays(7),
        Frequency.MONTHLY, Duration.ofDays(28),
        Frequency.YEARLY, Duration.ofDays(365));
    // Observance#getLatestOnset expands the rules up to 10 years ahead
    private static final int HORIZON_IN_YEARS = 10;
    // Invitations carry one timezone per distinct TZID they use, often a single one
    public static final int MAX_CUSTOM_TIMEZONES = 20;

    private final TimeZoneRegistryImpl delegate = new TimeZoneRegistryImpl();
    private final Set<String> customTimezoneIds = new HashSet<>();
    private final AtomicInteger remainingCustomTimezones;
    private long remainingExpandedCandidates = MAX_EXPANDED_CANDIDATES_PER_CALENDAR;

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

    // Charged on each walk: building the TimeZone, then registering it, expand the rules again
    private void assertRecurrenceCostIsBounded(String timezoneId, List<Observance> observances) {
        for (Observance observance : observances) {
            List<RRule<OffsetDateTime>> rrules = observance.getProperties(Property.RRULE);
            for (RRule<OffsetDateTime> rrule : rrules) {
                assertRecurrenceCostIsBounded(timezoneId, rrule.getRecur(), initialOnset(observance));
            }
        }
    }

    // Estimated without expanding the rule: limiting the emitted occurrences would not bound the walked periods
    private void assertRecurrenceCostIsBounded(String timezoneId, Recur<OffsetDateTime> recur, OffsetDateTime seed) {
        long candidatesPerPeriod = candidatesPerPeriod(recur);
        if (candidatesPerPeriod > MAX_CANDIDATES_PER_PERIOD) {
            throw new IllegalArgumentException("Too many BY* combinations in a recurrence rule of timezone " + timezoneId);
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime end = (seed.isAfter(now) ? seed : now).plusYears(HORIZON_IN_YEARS);
        // Read as any Temporal: ical4j keeps the type of the parsed value (eg a LocalDateTime), whatever the type parameter
        Recur<?> anyRecur = recur;
        Optional<OffsetDateTime> until = Optional.<Temporal>ofNullable(anyRecur.getUntil()).map(ICal4JTimeZoneRegistry::asUtcOnset);
        if (until.isPresent() && until.get().isBefore(end)) {
            end = until.get().isAfter(seed) ? until.get() : seed;
        }
        long walkedPeriods = walkedPeriods(recur, seed, end);
        // ical4j moves by INTERVAL times an int multiplier: past Integer.MAX_VALUE units, it overflows and never ends.
        // ical4j shifts the bounds of the walk by the offsets of the timezone (at most 18 hours) and may walk one more
        // period: one day is added on each side, and one period
        long walkedPeriodsWithMargin = walkedPeriods(recur, seed.minusDays(1), end.plusDays(1)) + 1;
        if ((long) Math.max(recur.getInterval(), 1) * walkedPeriodsWithMargin > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Too long recurrence walk in timezone " + timezoneId);
        }
        remainingExpandedCandidates -= Math.min(walkedPeriods * candidatesPerPeriod, remainingExpandedCandidates + 1);
        if (remainingExpandedCandidates < 0) {
            throw new IllegalArgumentException("Too costly recurrence rules in timezone " + timezoneId);
        }
    }

    // ical4j walks every period of the rule, even when few of them hold an occurrence
    private static long walkedPeriods(Recur<?> recur, OffsetDateTime from, OffsetDateTime to) {
        long units = Duration.between(from, to).dividedBy(SHORTEST_UNIT.get(recur.getFrequency()));
        return Math.max(0, units / Math.max(recur.getInterval(), 1)) + 1;
    }

    /**
     * Bounds the candidates ical4j builds in a period, repeated values included. BYDAY stands for every matching day of
     * the period (53 weeks of a year, 5 of a month) and BYMONTHDAY of a YEARLY rule without BYMONTH for each month. A
     * list that only filters the candidates (eg BYMONTH of a DAILY rule) is counted as well: this errs on the safe side.
     */
    private static long candidatesPerPeriod(Recur<?> recur) {
        boolean yearly = recur.getFrequency() == Frequency.YEARLY;
        long dayWeight = switch (recur.getFrequency()) {
            case YEARLY -> recur.getWeekNoList().isEmpty() && recur.getMonthList().isEmpty() ? 53 : 5;
            case MONTHLY -> 5;
            default -> 1;
        };
        long monthDayWeight = yearly && recur.getMonthList().isEmpty() ? 12 : 1;
        return Stream.of(
                (long) recur.getSecondList().size(),
                (long) recur.getMinuteList().size(),
                (long) recur.getHourList().size(),
                recur.getDayList().size() * dayWeight,
                recur.getMonthDayList().size() * monthDayWeight,
                (long) recur.getYearDayList().size(),
                recur.getWeekNoList().size() * 7L,
                (long) recur.getMonthList().size())
            .mapToLong(Long::longValue)
            .filter(size -> size > 0)
            .reduce(1L, (a, b) -> Math.min(a * b, MAX_CANDIDATES_PER_PERIOD + 1));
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
