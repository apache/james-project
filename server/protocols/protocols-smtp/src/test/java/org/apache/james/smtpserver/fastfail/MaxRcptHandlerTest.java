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

package org.apache.james.smtpserver.fastfail;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.commons.configuration2.BaseHierarchicalConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

class MaxRcptHandlerTest {
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void setUp() {
        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger(MaxRcptHandler.class)).addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        ((Logger) LoggerFactory.getLogger(MaxRcptHandler.class)).detachAppender(logs);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 99})
    void initShouldWarnAboutALimitBelowTheOneRfc5321AsksFor(int maxRcpt) throws Exception {
        new MaxRcptHandler().init(configuration(maxRcpt));

        assertThat(logs.list)
            .anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).contains("RFC 5321 section 4.5.3.1.8");
            });
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 100, MaxRcptHandler.DEFAULT_MAX_RCPT})
    void initShouldNotWarnAboutALimitRfc5321Accepts(int maxRcpt) throws Exception {
        new MaxRcptHandler().init(configuration(maxRcpt));

        assertThat(logs.list).noneMatch(event -> event.getLevel() == Level.WARN);
    }

    private static BaseHierarchicalConfiguration configuration(int maxRcpt) {
        BaseHierarchicalConfiguration configuration = new BaseHierarchicalConfiguration();
        configuration.addProperty("maxRcpt", maxRcpt);
        return configuration;
    }
}
