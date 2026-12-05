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

package org.apache.james.transport;

import java.io.IOException;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import jakarta.mail.internet.AddressException;

import org.apache.james.core.MailAddress;
import org.bouncycastle.asn1.ASN1Encodable;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.ASN1Primitive;
import org.bouncycastle.asn1.ASN1Sequence;
import org.bouncycastle.asn1.ASN1String;
import org.bouncycastle.asn1.ASN1TaggedObject;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x500.style.IETFUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The mail addresses a signer certificate is issued for (RFC 8550 section 3): the rfc822Name and SmtpUTF8Mailbox
 * (RFC 8398) entries of its subjectAltName, or, without any, the EMAILADDRESS of its subject.
 *
 * The number of addresses the certificate declares is kept apart from the addresses that could be read: a certificate
 * declaring addresses none of which can be read names no sender.
 */
public class SignerAddresses {
    private static final Logger LOGGER = LoggerFactory.getLogger(SignerAddresses.class);
    private static final int OTHER_NAME = 0;
    private static final int RFC822_NAME = 1;
    private static final ASN1ObjectIdentifier SMTP_UTF8_MAILBOX = new ASN1ObjectIdentifier("1.3.6.1.5.5.7.8.9");
    // A certificate whose subjectAltName cannot be read is considered to declare addresses that cannot be read
    private static final SignerAddresses UNREADABLE = new SignerAddresses(1, List.of());

    public static SignerAddresses of(X509Certificate certificate) {
        Optional<List<String>> subjectAltNames = mailboxSubjectAltNames(certificate);
        if (subjectAltNames.isEmpty()) {
            return UNREADABLE;
        }
        if (!subjectAltNames.get().isEmpty()) {
            return parsed(subjectAltNames.get());
        }
        return parsed(Arrays.stream(X500Name.getInstance(certificate.getSubjectX500Principal().getEncoded()).getRDNs(BCStyle.EmailAddress))
            .map(rdn -> IETFUtils.valueToString(rdn.getFirst().getValue()))
            .toList());
    }

    private static SignerAddresses parsed(List<String> names) {
        return new SignerAddresses(names.size(), names.stream()
            .flatMap(name -> parse(name).stream())
            .toList());
    }

    private static Optional<List<String>> mailboxSubjectAltNames(X509Certificate certificate) {
        try {
            Collection<List<?>> names = Optional.ofNullable(certificate.getSubjectAlternativeNames()).orElse(List.of());
            return Optional.of(names.stream()
                .filter(name -> name.size() >= 2)
                .flatMap(name -> mailboxName(name).stream())
                .toList());
        } catch (CertificateParsingException e) {
            LOGGER.info("Could not read the subject alternative names of {}", certificate.getSubjectX500Principal(), e);
            return Optional.empty();
        }
    }

    private static Optional<String> mailboxName(List<?> name) {
        if (Integer.valueOf(RFC822_NAME).equals(name.get(0))) {
            return Optional.of(String.valueOf(name.get(1)));
        }
        if (Integer.valueOf(OTHER_NAME).equals(name.get(0)) && name.get(1) instanceof byte[] encoded) {
            return smtpUtf8Mailbox(encoded);
        }
        return Optional.empty();
    }

    /**
     * An otherName is returned DER encoded: OtherName ::= SEQUENCE { type-id OBJECT IDENTIFIER, value [0] EXPLICIT ANY }.
     * A SmtpUTF8Mailbox otherName that cannot be read is still an address the certificate declares.
     */
    private static Optional<String> smtpUtf8Mailbox(byte[] encoded) {
        ASN1Sequence otherName;
        try {
            ASN1Primitive primitive = ASN1Primitive.fromByteArray(encoded);
            if (primitive instanceof ASN1TaggedObject tagged) {
                primitive = tagged.getBaseObject().toASN1Primitive();
            }
            otherName = ASN1Sequence.getInstance(primitive);
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
        if (otherName.size() < 2 || !SMTP_UTF8_MAILBOX.equals(otherName.getObjectAt(0))) {
            return Optional.empty();
        }
        try {
            ASN1Encodable value = ASN1TaggedObject.getInstance(otherName.getObjectAt(1)).getExplicitBaseObject();
            return Optional.of(((ASN1String) value).getString());
        } catch (RuntimeException e) {
            LOGGER.info("Could not read a SmtpUTF8Mailbox subject alternative name");
            return Optional.of("");
        }
    }

    private final int declared;
    private final List<MailAddress> addresses;

    private SignerAddresses(int declared, List<MailAddress> addresses) {
        this.declared = declared;
        this.addresses = addresses;
    }

    /**
     * RFC 8550 section 3: a certificate naming no e-mail address is accepted, otherwise one of its addresses needs to
     * be one of the senders.
     */
    public boolean matchesOneOf(List<MailAddress> senders) {
        return declared == 0 || addresses.stream()
            .anyMatch(signerAddress -> senders.stream().anyMatch(sender -> sameAddress(signerAddress, sender)));
    }

    public static Optional<MailAddress> parse(String address) {
        try {
            return Optional.of(new MailAddress(address));
        } catch (AddressException e) {
            return Optional.empty();
        }
    }

    /**
     * RFC 8550 section 3: the domain is compared ignoring its case, and so is the local part.
     */
    public static boolean sameAddress(MailAddress signerAddress, MailAddress sender) {
        return signerAddress.getLocalPart().equalsIgnoreCase(sender.getLocalPart())
            && signerAddress.getDomain().equals(sender.getDomain());
    }
}
