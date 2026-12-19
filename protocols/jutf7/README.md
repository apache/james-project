<!--
    Licensed to the Apache Software Foundation (ASF) under one
    or more contributor license agreements. See the NOTICE file
    distributed with this work for additional information
    regarding copyright ownership. The ASF licenses this file
    to you under the Apache License, Version 2.0 (the
    "License"); you may not use this file except in compliance
    with the License. You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

    Unless required by applicable law or agreed to in writing,
    software distributed under the License is distributed on an
    "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
    KIND, either express or implied. See the License for the
    specific language governing permissions and limitations
    under the License.
-->

# jutf7

The UTF-7 (RFC 2152) and modified UTF-7 (RFC 3501 section 5.1.3) charsets for Java. They are registered upon being in the classpath.

This is the [jutf7](http://jutf7.sourceforge.net) library of J.T. Beetstra, Copyright (c) 2006,2008 J.T. Beetstra, under the MIT
license: see [LICENSE.txt](LICENSE.txt). It was imported from the [BlueMind copy](https://github.com/bluemind-net/jutf7), at commit
`ba9473a387`. The sources keep their package, license headers and formatting, in order to be compared with it.

Changes from that commit:

 - `UTF7StyleCharsetDecoder`: the bytes out of US-ASCII, and a sequence truncated by the end of the input, are handled as malformed
   input: reported, replaced or ignored, as asked to the decoder.
