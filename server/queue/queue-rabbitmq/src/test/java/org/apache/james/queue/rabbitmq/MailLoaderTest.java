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
 ***************************************************************/

package org.apache.james.queue.rabbitmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;

import org.apache.james.blob.api.PlainBlobId;
import org.apache.james.blob.api.Store;
import org.apache.james.blob.mail.MimeMessagePartsId;
import org.apache.james.lifecycle.api.Disposable;
import org.apache.james.queue.api.MailQueue;
import org.apache.mailet.Mail;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;

class MailLoaderTest {
    @Test
    void storeExceptionShouldBePropagated() {
        Store<MimeMessage, MimeMessagePartsId> store = mock(Store.class);
        when(store.read(any())).thenReturn(Mono.error(new RuntimeException("Cassandra problem")));
        MailReferenceDTO dto = mock(MailReferenceDTO.class);
        when(dto.toMailReference(any())).thenReturn(mock(MailReference.class));
        MailLoader loader = new MailLoader(store, new PlainBlobId.Factory());

        String result = loader.load(dto)
            .thenReturn("continued")
            .onErrorResume(RuntimeException.class, e -> Mono.just("caught"))
            .block();
        assertThat(result).isEqualTo("caught");
    }

    @Test
    void messageShouldBeDisposedWhenItCannotBeSetOnTheMail() throws Exception {
        MimeMessage message = mock(MimeMessage.class, withSettings().extraInterfaces(Disposable.class));
        Store<MimeMessage, MimeMessagePartsId> store = mock(Store.class);
        when(store.read(any())).thenReturn(Mono.just(message));
        Mail mail = mock(Mail.class);
        doThrow(new MessagingException("bad message")).when(mail).setMessage(message);
        MailReference mailReference = mock(MailReference.class);
        when(mailReference.getMail()).thenReturn(mail);
        MailReferenceDTO dto = mock(MailReferenceDTO.class);
        when(dto.toMailReference(any())).thenReturn(mailReference);
        MailLoader loader = new MailLoader(store, new PlainBlobId.Factory());

        assertThatThrownBy(() -> loader.load(dto).block())
            .hasCauseInstanceOf(MailQueue.MailQueueException.class);
        verify((Disposable) message).dispose();
    }
}