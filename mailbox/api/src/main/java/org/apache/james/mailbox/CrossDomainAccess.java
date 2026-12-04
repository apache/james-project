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

package org.apache.james.mailbox;

import org.apache.james.core.Username;

/**
 * Whether users may access the resources of users of other domains, mailbox sharing and delegation alike.
 *
 * <p>Disabled unless the <code>james.rights.crossdomain.allow</code> JVM property is set to true.</p>
 */
public class CrossDomainAccess {
    public static final String PROPERTY = "james.rights.crossdomain.allow";

    public static boolean isAllowed() {
        return Boolean.parseBoolean(System.getProperty(PROPERTY, "false"));
    }

    public static boolean isAllowed(Username user, Username otherUser) {
        return isAllowed() || user.getDomainPart().equals(otherUser.getDomainPart());
    }

    private CrossDomainAccess() {
    }
}
