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
package org.apache.james.queue.jms;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.StringTokenizer;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import jakarta.jms.BytesMessage;
import jakarta.jms.Connection;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import jakarta.jms.MessageConsumer;
import jakarta.jms.MessageProducer;
import jakarta.jms.ObjectMessage;
import jakarta.jms.Queue;
import jakarta.jms.QueueBrowser;
import jakarta.jms.Session;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.MimeMessage;

import org.apache.commons.collections.iterators.EnumerationIterator;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.james.core.MailAddress;
import org.apache.james.core.MaybeSender;
import org.apache.james.lifecycle.api.Disposable;
import org.apache.james.lifecycle.api.LifecycleUtil;
import org.apache.james.metrics.api.Gauge;
import org.apache.james.metrics.api.GaugeRegistry;
import org.apache.james.metrics.api.Metric;
import org.apache.james.metrics.api.MetricFactory;
import org.apache.james.metrics.api.TimeMetric;
import org.apache.james.queue.api.MailPrioritySupport;
import org.apache.james.queue.api.MailQueue;
import org.apache.james.queue.api.MailQueueItemDecoratorFactory;
import org.apache.james.queue.api.MailQueueName;
import org.apache.james.queue.api.ManageableMailQueue;
import org.apache.james.server.core.MailImpl;
import org.apache.james.server.core.MimeMessageWrapper;
import org.apache.mailet.Attribute;
import org.apache.mailet.AttributeName;
import org.apache.mailet.AttributeUtils;
import org.apache.mailet.AttributeValue;
import org.apache.mailet.Mail;
import org.apache.mailet.PerRecipientHeaders;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.fge.lambdas.Throwing;
import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterators;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * <p>
 * {@link MailQueue} implementation which use a JMS Queue for the<br>
 * {@link MailQueue}. This implementation should work with every JMS 1.1.0
 * implementation
 * </p>
 * <p>
 * It use {@link ObjectMessage} with a byte array as payload to store the
 * {@link Mail} objects.
 * </p>
 */
public class JMSCacheableMailQueue implements ManageableMailQueue, JMSSupport, MailPrioritySupport, Disposable {

    private final Flux<MailQueueItem> flux;

    protected static void closeSession(Session session) {
        if (session != null) {
            try {
                session.close();
            } catch (JMSException e) {
                // Ignore. See JAMES-2509
            }
        }
    }

    protected static void closeConsumer(MessageConsumer consumer) {
        if (consumer != null) {
            try {
                consumer.close();
            } catch (JMSException e) {
                // Ignore. See JAMES-2509
            }
        }
    }

    protected static void rollback(Session session) {
        if (session != null) {
            try {
                session.rollback();
            } catch (JMSException e) {
                LOGGER.error("Error while rolling session back", e);
            }
        }
    }

    private static void closeBrowser(QueueBrowser browser) {
        if (browser != null) {
            try {
                browser.close();
            } catch (JMSException e) {
                // Ignore. See JAMES-2509
            }
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(JMSCacheableMailQueue.class);
    private static final String LIKE_ESCAPE_CHARACTER = "\\";
    private static final String LIKE_ESCAPE = " ESCAPE '" + LIKE_ESCAPE_CHARACTER + "'";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final TypeReference<List<String>> RECIPIENT_LIST_TYPE = new TypeReference<>() { };

    public static final String FORCE_DELIVERY = "FORCE_DELIVERY";
    private static final String JAMES_MAIL_ATTR_PROP_PREFIX = "JAMES_ATTR_";

    protected static String encodeAttributePropertyName(String attributeName) {
        StringBuilder sb = new StringBuilder(JAMES_MAIL_ATTR_PROP_PREFIX);
        for (int i = 0; i < attributeName.length(); i++) {
            char c = attributeName.charAt(i);
            if (Character.isJavaIdentifierPart(c)) {
                sb.append(c);
            } else {
                sb.append(String.format("_%04x_", (int) c));
            }
        }
        return sb.toString();
    }

    protected static String encodePerRecipientHeaderPropertyName(String recipientAddress) {
        StringBuilder sb = new StringBuilder(JAMES_MAIL_PER_RECIPIENT_HEADERS).append('_');
        for (int i = 0; i < recipientAddress.length(); i++) {
            char c = recipientAddress.charAt(i);
            if (Character.isJavaIdentifierPart(c)) {
                sb.append(c);
            } else {
                sb.append(String.format("_%04x_", (int) c));
            }
        }
        return sb.toString();
    }

    protected static String decodePerRecipientHeaderPropertyName(String propertyName) {
        String encoded = propertyName.substring((JAMES_MAIL_PER_RECIPIENT_HEADERS + "_").length());
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < encoded.length()) {
            if (encoded.charAt(i) == '_' && i + 5 < encoded.length() && encoded.charAt(i + 5) == '_') {
                try {
                    int charCode = Integer.parseInt(encoded.substring(i + 1, i + 5), 16);
                    sb.append((char) charCode);
                    i += 6;
                    continue;
                } catch (NumberFormatException e) {
                    // Not encoded hex, fall through
                }
            }
            sb.append(encoded.charAt(i));
            i++;
        }
        return sb.toString();
    }

    protected final MailQueueName queueName;
    protected final Connection connection;
    protected final MailQueueItemDecoratorFactory mailQueueItemDecoratorFactory;
    protected final Metric enqueuedMailsMetric;
    protected final Metric dequeuedMailsMetric;
    protected final MetricFactory metricFactory;
    protected final GaugeRegistry gaugeRegistry;

    private final Joiner joiner;
    private final Splitter splitter;

    public JMSCacheableMailQueue(ConnectionFactory connectionFactory, MailQueueItemDecoratorFactory mailQueueItemDecoratorFactory,
                                 MailQueueName queueName, MetricFactory metricFactory,
                                 GaugeRegistry gaugeRegistry) {
        try {
            connection = connectionFactory.createConnection();
            connection.start();
        } catch (JMSException e) {
            throw new RuntimeException(e);
        }
        this.mailQueueItemDecoratorFactory = mailQueueItemDecoratorFactory;
        this.queueName = queueName;
        this.metricFactory = metricFactory;
        this.enqueuedMailsMetric = metricFactory.generate(ENQUEUED_METRIC_NAME_PREFIX + queueName.asString());
        this.dequeuedMailsMetric = metricFactory.generate(DEQUEUED_METRIC_NAME_PREFIX + queueName.asString());

        this.gaugeRegistry = gaugeRegistry;
        this.gaugeRegistry.register(QUEUE_SIZE_METRIC_NAME_PREFIX + queueName.asString(), queueSizeGauge());

        this.joiner = Joiner.on(JAMES_MAIL_SEPARATOR).skipNulls();
        this.splitter = Splitter.on(JAMES_MAIL_SEPARATOR)
                .omitEmptyStrings() // ignore null values. See JAMES-1294
                .trimResults();
        flux = Mono.defer(this::deQueueOneItem).repeat();
    }

    /**
     * To allow connection reuse (the queue is cacheable), we don't close the queue
     * on close(), use {@link JMSCacheableMailQueue#dispose} to release resources
     */
    @Override
    public void close() {
    }

    @Override
    public MailQueueName getName() {
        return queueName;
    }

    /**
     * <p>
     * Dequeues a mail when it is ready to process. As JMS does not support delay scheduling out-of-the box,
     * we use a messageselector to check if a mail is ready. For this a
     * {@link MessageConsumer#receive(long)} is used with a timeout of 10
     * seconds.
     * </p>
     * <p>
     * Many JMS implementations support better solutions for this, so this
     * should get overridden by these implementations
     * </p>
     */
    @Override
    public Flux<MailQueueItem> deQueue() {
        return flux;
    }

    private Mono<MailQueueItem> deQueueOneItem() {
        Session session = null;
        MessageConsumer consumer = null;
        try {
            session = connection.createSession(true, Session.SESSION_TRANSACTED);
            Queue queue = session.createQueue(queueName.asString());
            consumer = session.createConsumer(queue, getMessageSelector());

            Message message = consumer.receive(10000);

            if (message != null && hasNoPayload(message)) {
                // Can happen when the broker replaced an incomplete large message: drop it so that it does not block the queue
                LOGGER.error("Discarding message {} from queue {} as it has no payload", message.getJMSMessageID(), queueName.asString());
                session.commit();
                closeConsumer(consumer);
                closeSession(session);
            } else if (message != null) {
                dequeuedMailsMetric.increment();
                return createMailQueueItem(session, consumer, message);
            } else {
                session.commit();
                closeConsumer(consumer);
                closeSession(session);
            }
        } catch (Exception e) {
            rollback(session);
            closeConsumer(consumer);
            closeSession(session);
            if (isInterrupt(e)) {
                Thread.currentThread().interrupt();
                return Mono.empty();
            }
            return Mono.error(new MailQueueException("Unable to dequeue next message", e));
        }
        return Mono.empty();
    }

    private static boolean hasNoPayload(Message message) throws JMSException {
        return message instanceof ObjectMessage objectMessage && objectMessage.getObject() == null;
    }

    private static boolean isInterrupt(Throwable e) {
        if (e instanceof InterruptedException) {
            return true;
        }
        if (e == null) {
            return false;
        }
        return isInterrupt(e.getCause());
    }

    @Override
    public void enQueue(Mail mail, Duration delay) throws MailQueueException {
        TimeMetric timeMetric = metricFactory.timer(ENQUEUED_TIMER_METRIC_NAME_PREFIX + queueName.asString());

        long nextDeliveryTimestamp = computeNextDeliveryTimestamp(delay);

        try {

            int rawPriority = AttributeUtils.getValueAndCastFromMail(mail, MAIL_PRIORITY, Integer.class)
                .orElse(NORMAL_PRIORITY);
            int msgPrio = Math.max(0, Math.min(9, rawPriority));

            Map<String, Object> props = getJMSProperties(mail, nextDeliveryTimestamp);
            produceMail(props, msgPrio, mail);

            enqueuedMailsMetric.increment();
        } catch (Exception e) {
            throw new MailQueueException("Unable to enqueue mail " + mail, e);
        } finally {
            timeMetric.stopAndPublish();
        }
    }

    public long computeNextDeliveryTimestamp(Duration delay) {
        if (!delay.isNegative()) {
            try {
                return ZonedDateTime.now()
                    .plus(delay)
                    .toInstant()
                    .toEpochMilli();
            } catch (DateTimeException | ArithmeticException e) {
                LOGGER.warn("The {} was caused by conversation {} followed by addition to current timestamp. Falling back to Long.MAX_VALUE.",
                        e.getMessage(), delay);

                return Long.MAX_VALUE;
            }
        }
        return NO_DELAY;
    }

    @Override
    public void enQueue(Mail mail) throws MailQueueException {
        enQueue(mail, NO_DELAY, TimeUnit.MILLISECONDS);
    }

    @Override
    public Publisher<Void> enqueueReactive(Mail mail) {
        return Mono.fromRunnable(Throwing.runnable(() -> enQueue(mail)).sneakyThrow());
    }

    /**
     * Produce the mail to the JMS Queue
     */
    protected void produceMail(Map<String, Object> props, int msgPrio, Mail mail) throws JMSException, MessagingException, IOException {
        // JMS sessions are not thread safe: use a dedicated session for each enqueue
        try (Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
             MessageProducer producer = session.createProducer(session.createQueue(queueName.asString()))) {
            produceMail(session, producer, props, msgPrio, mail);
        }
    }

    private void produceMail(Session session, MessageProducer producer, Map<String, Object> props, int msgPrio, Mail mail) throws JMSException, MessagingException, IOException {
        ObjectMessage message = session.createObjectMessage();

        for (Map.Entry<String, Object> entry : props.entrySet()) {
            message.setObjectProperty(entry.getKey(), entry.getValue());
        }

        long size = mail.getMessageSize();
        ByteArrayOutputStream out;
        if (size > -1) {
            out = new ByteArrayOutputStream((int) size);
        } else {
            out = new ByteArrayOutputStream();
        }
        mail.getMessage().writeTo(out);

        // store the byte array in a ObjectMessage so we can use a
        // SharedByteArrayInputStream later
        // without the need of copy the day
        message.setObject(out.toByteArray());

        producer.send(message, Message.DEFAULT_DELIVERY_MODE, msgPrio, Message.DEFAULT_TIME_TO_LIVE);
    }

    protected Map<String, Object> getJMSProperties(Mail mail, long nextDelivery) throws MessagingException {
        Map<String, Object> props = new HashMap<>();
        props.put(JAMES_NEXT_DELIVERY, nextDelivery);
        props.put(JAMES_MAIL_ERROR_MESSAGE, mail.getErrorMessage());
        props.put(JAMES_MAIL_LAST_UPDATED, mail.getLastUpdated().getTime());
        props.put(JAMES_MAIL_MESSAGE_SIZE, mail.getMessageSize());
        props.put(JAMES_MAIL_NAME, mail.getName());

        mail.getPerRecipientSpecificHeaders().getHeadersByRecipient()
            .asMap()
            .forEach((recipient, headers) -> props.put(encodePerRecipientHeaderPropertyName(recipient.asString()),
                Joiner.on('\n')
                    .join(headers.stream()
                        .map(PerRecipientHeaders.Header::asString)
                        .collect(ImmutableList.toImmutableList()))));

        String recipientsAsString = joiner.join(mail.getRecipients());

        props.put(JAMES_MAIL_RECIPIENTS, recipientsAsString);
        props.put(JAMES_MAIL_RECIPIENTS_LIST, recipientsAsJson(mail));
        props.put(JAMES_MAIL_REMOTEADDR, mail.getRemoteAddr());
        props.put(JAMES_MAIL_REMOTEHOST, mail.getRemoteHost());

        String sender = mail.getMaybeSender().asString("");

        props.putAll(mail.attributes()
            .flatMap(attribute -> attribute.getValue().toJson().map(JsonNode::toString).map(s -> Pair.of(encodeAttributePropertyName(attribute.getName().asString()), s)).stream())
            .collect(ImmutableMap.toImmutableMap(Pair::getKey, Pair::getValue)));

        ImmutableList<String> attributeNames = mail.attributeNames()
            .map(AttributeName::asString)
            .collect(ImmutableList.toImmutableList());

        props.put(JAMES_MAIL_ATTRIBUTE_NAMES, joiner.join(attributeNames));
        props.put(JAMES_MAIL_SENDER, sender);
        props.put(JAMES_MAIL_STATE, mail.getState());

        return props;
    }

    /**
     * Create the complete Mail from the JMS Message. So the created
     * {@link Mail} is completely populated
     *
     * @param message
     * @return the complete mail
     * @throws MessagingException
     * @throws JMSException
     */
    protected final Mail createMail(Message message) throws MessagingException, JMSException {
        return populateMail(message).mimeMessage(mimeMessage(message)).build();
    }

    /**
     * Return a MimeMessage extracted from the input Message. The
     * {@link MimeMessage} is read from the JMS Message. This implementation use
     * a {@link BytesMessage}
     *
     * @param message
     * @throws MessagingException
     */
    protected MimeMessage mimeMessage(Message message) throws MessagingException, JMSException {
        if (message instanceof ObjectMessage) {
            return new MimeMessageWrapper(new MimeMessageObjectMessageSource((ObjectMessage) message));
        } else {
            throw new MailQueueException("Not supported JMS Message received " + message);
        }
    }

    /**
     * Populate Mail with values from Message. This exclude the
     * {@link MimeMessage}
     *
     * @param message
     * @throws JMSException
     */
    protected MailImpl.Builder populateMail(Message message) throws JMSException {
        String name = message.getStringProperty(JAMES_MAIL_NAME);
        MailImpl.Builder builder = MailImpl.builder().name(name);
        builder.errorMessage(message.getStringProperty(JAMES_MAIL_ERROR_MESSAGE));
        builder.lastUpdated(new Date(message.getLongProperty(JAMES_MAIL_LAST_UPDATED)));
        Enumeration<String> properties = message.getPropertyNames();

        PerRecipientHeaders perRecipientHeaders = new PerRecipientHeaders();
        ImmutableList.copyOf(properties.asIterator())
            .stream()
            .filter(property -> property.startsWith(JAMES_MAIL_PER_RECIPIENT_HEADERS + "_") || property.startsWith(JAMES_MAIL_PER_RECIPIENT_HEADERS + "-"))
            .flatMap(property -> {
                try {
                    String recipientStr;
                    if (property.startsWith(JAMES_MAIL_PER_RECIPIENT_HEADERS + "_")) {
                        recipientStr = decodePerRecipientHeaderPropertyName(property);
                    } else {
                        recipientStr = property.substring(JAMES_MAIL_PER_RECIPIENT_HEADERS.length() + 1);
                    }
                    MailAddress address = new MailAddress(recipientStr);
                    String headers = message.getStringProperty(property);
                    return Splitter.on('\n').splitToStream(headers)
                        .map(PerRecipientHeaders.Header::fromString)
                        .map(header -> Pair.of(address, header));
                } catch (AddressException | JMSException e) {
                    LOGGER.error("Error deserializing per-recipient header", e);
                    return Stream.empty();
                }
            })
            .forEach(pair -> perRecipientHeaders.addHeaderForRecipient(pair.getValue(), pair.getKey()));
        if (!perRecipientHeaders.getHeadersByRecipient().isEmpty()) {
            builder.addAllHeadersForRecipients(perRecipientHeaders);
        }

        Optional<String> invalidRecipient = Optional.empty();
        for (String token : recipients(message)) {
            try {
                MailAddress rcpt = new MailAddress(token);
                builder.addRecipient(rcpt);
            } catch (AddressException e) {
                LOGGER.error("Unable to parse the recipient address {} for mail {}", token, name, e);
                invalidRecipient = Optional.of(token);
            }
        }
        builder.remoteAddr(message.getStringProperty(JAMES_MAIL_REMOTEADDR));
        builder.remoteHost(message.getStringProperty(JAMES_MAIL_REMOTEHOST));

        String attributeNames = message.getStringProperty(JAMES_MAIL_ATTRIBUTE_NAMES);

        builder.addAttributes(
            splitter.splitToStream(attributeNames)
            .flatMap(attributeName -> mailAttribute(message, attributeName))
            .collect(ImmutableList.toImmutableList()));

        builder.sender(MaybeSender.getMailSender(message.getStringProperty(JAMES_MAIL_SENDER)).asOptional());
        builder.state(message.getStringProperty(JAMES_MAIL_STATE));
        // Do not process a mail missing some of its recipients as if it was valid
        invalidRecipient.ifPresent(token -> builder.state(Mail.ERROR)
            .errorMessage("Unable to parse the recipient address " + token));
        return builder;
    }

    private static String recipientsAsJson(Mail mail) throws MessagingException {
        try {
            return OBJECT_MAPPER.writeValueAsString(mail.getRecipients().stream()
                .map(MailAddress::asString)
                .collect(ImmutableList.toImmutableList()));
        } catch (JsonProcessingException e) {
            throw new MessagingException("Unable to serialize the recipients", e);
        }
    }

    /**
     * Reads the recipient list, falling back to the ';' separated property for messages enqueued before
     * the unambiguous list property was written.
     */
    private static List<String> recipients(Message message) throws JMSException {
        String recipientList = message.getStringProperty(JAMES_MAIL_RECIPIENTS_LIST);
        if (recipientList != null) {
            try {
                return OBJECT_MAPPER.readValue(recipientList, RECIPIENT_LIST_TYPE);
            } catch (JsonProcessingException e) {
                JMSException jmsException = new JMSException("Unable to read the recipient list " + recipientList);
                jmsException.initCause(e);
                throw jmsException;
            }
        }
        String recipients = message.getStringProperty(JAMES_MAIL_RECIPIENTS);
        if (recipients == null) {
            return ImmutableList.of();
        }
        List<String> tokens = new ArrayList<>();
        StringTokenizer recipientTokenizer = new StringTokenizer(recipients, JAMES_MAIL_SEPARATOR);
        while (recipientTokenizer.hasMoreTokens()) {
            tokens.add(recipientTokenizer.nextToken());
        }
        return tokens;
    }

    private Stream<Attribute> mailAttribute(Message message, String name) {
        // Now cast the property back to Serializable and set it as attribute.
        // See JAMES-1241. Property name is encoded to ensure it is a valid JMS identifier.
        String encodedPropName = encodeAttributePropertyName(name);
        Object attrValue;
        try {
            attrValue = message.getObjectProperty(encodedPropName);
            if (attrValue == null) {
                attrValue = message.getObjectProperty(name);
            }
        } catch (Exception e) {
            LOGGER.warn("Error reading mail attribute {} from JMS message. Skipping attribute.", name, e);
            return Stream.empty();
        }

        if (attrValue == null) {
            return Stream.empty();
        }

        if (attrValue instanceof String) {
            try {
                return Stream.of(new Attribute(AttributeName.of(name), AttributeValue.fromJsonString((String) attrValue)));
            } catch (IOException e) {
                LOGGER.error("Error deserializing mail attribute {} with value {}", name, attrValue, e);
            }
        } else {
            LOGGER.error("Not supported mail attribute {} of type {} for mail {}", name, attrValue, name);
        }
        return Stream.empty();
    }

    private Gauge<Long> queueSizeGauge() {
        return () -> Throwing.supplier(this::getSize).get();
    }

    @Override
    public String toString() {
        return "MailQueue:" + queueName.asString();
    }

    /**
     * Create a {@link org.apache.james.queue.api.MailQueue.MailQueueItem} for the given parameters
     *
     * @param session
     * @param consumer
     * @param message
     * @return item
     * @throws JMSException
     * @throws MessagingException
     */
    protected Mono<MailQueueItem> createMailQueueItem(Session session, MessageConsumer consumer, Message message) throws JMSException, MessagingException {
        Mail mail = createMail(message);
        JMSMailQueueItem jmsMailQueueItem = new JMSMailQueueItem(mail, session, consumer);
        return Mono.just(mailQueueItemDecoratorFactory.decorate(jmsMailQueueItem, queueName));
    }

    protected String getMessageSelector() {
        return JAMES_NEXT_DELIVERY + " <= " + System.currentTimeMillis() + " OR " + FORCE_DELIVERY + " = true";
    }

    @Override
    public long getSize() throws MailQueueException {
        try (Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
             QueueBrowser browser = session.createBrowser(session.createQueue(queueName.asString()))) {
            Enumeration<?> enumeration = browser.getEnumeration();
            return Iterators.size(new EnumerationIterator(enumeration));
        } catch (Exception e) {
            LOGGER.error("Unable to get size of queue {}", queueName, e);
            throw new MailQueueException("Unable to get size of queue " + queueName.asString(), e);
        }
    }

    @Override
    public long flush() throws MailQueueException {
        boolean first = true;
        long count = 0;
        try (Session session = connection.createSession(true, Session.SESSION_TRANSACTED)) {
            Queue queue = session.createQueue(queueName.asString());
            try (MessageConsumer consumer = session.createConsumer(queue)) {
                try (MessageProducer producer = session.createProducer(queue)) {

                    Message message = null;
                    while (first || message != null) {
                        if (first) {
                            // give the consumer 2000 ms to receive messages
                            message = consumer.receive(2000);
                        } else {
                            message = consumer.receiveNoWait();
                        }
                        first = false;

                        if (message != null) {
                            Message m = copy(session, message);
                            m.setBooleanProperty(FORCE_DELIVERY, true);
                            producer.send(m, message.getJMSDeliveryMode(), message.getJMSPriority(), message.getJMSExpiration());
                            count++;
                        }
                    }
                    session.commit();
                    return count;
                }
            }
        } catch (Exception e) {
            LOGGER.error("Unable to flush mail", e);
            throw new MailQueueException("Unable to get size of queue " + queueName.asString(), e);
        }
    }

    @Override
    public long clear() throws MailQueueException {
        return count(removeWithSelector(null));
    }

    protected long count(List<Message> msgs) {
        if (msgs == null) {
            return -1;
        } else {
            return msgs.size();
        }
    }

    /**
     * Remove messages with the given selector
     *
     * @param selector
     * @return messages
     */
    public List<Message> removeWithSelector(String selector) throws MailQueueException {
        boolean first = true;
        List<Message> messages = new ArrayList<>();

        try {
            try (Session session = connection.createSession(true, Session.SESSION_TRANSACTED)) {
                Queue queue = session.createQueue(queueName.asString());
                try (MessageConsumer consumer = session.createConsumer(queue, selector)) {
                    Message message = null;
                    while (first || message != null) {
                        if (first) {
                            // give the consumer 2000 ms to receive messages
                            message = consumer.receive(2000);
                        } else {
                            message = consumer.receiveNoWait();
                        }
                        first = false;
                        if (message != null) {
                            messages.add(message);
                        }
                    }
                }
                session.commit();
            }
            return messages;
        } catch (Exception e) {
            throw new MailQueueException("Unable to remove mails", e);
        }
    }

    /**
     * Create a copy of the given {@link Message}. This includes the properties
     * and the payload
     *
     * @param session
     * @param m
     * @return copy
     * @throws JMSException
     */
    @SuppressWarnings("unchecked")
    protected Message copy(Session session, Message m) throws JMSException {
        ObjectMessage message = (ObjectMessage) m;
        ObjectMessage copy = session.createObjectMessage(message.getObject());

        Enumeration<String> properties = message.getPropertyNames();
        while (properties.hasMoreElements()) {
            String name = properties.nextElement();
            copy.setObjectProperty(name, message.getObjectProperty(name));
        }

        return copy;
    }

    @Override
    public long remove(Type type, String value) throws MailQueueException {
        // The value is escaped: it must not alter the selector, nor act as a LIKE pattern
        switch (type) {
            case Name:
                return count(removeWithSelector(JAMES_MAIL_NAME + " = " + quote(value)));
            case Sender:
                return count(removeWithSelector(JAMES_MAIL_SENDER + " = " + quote(value)));
            case Recipient:
                String pattern = escapeLikePattern(value);
                return count(removeWithSelector(
                    String.join(" or ",
                        JAMES_MAIL_RECIPIENTS + " = " + quote(value), // = value
                        JAMES_MAIL_RECIPIENTS + " LIKE " + quote(pattern + JAMES_MAIL_SEPARATOR + "%") + LIKE_ESCAPE, // LIKE value;%
                        JAMES_MAIL_RECIPIENTS + " LIKE " + quote("%" + JAMES_MAIL_SEPARATOR + pattern + JAMES_MAIL_SEPARATOR + "%") + LIKE_ESCAPE, // LIKE %;value;%
                        JAMES_MAIL_RECIPIENTS + " LIKE " + quote("%" + JAMES_MAIL_SEPARATOR + pattern) + LIKE_ESCAPE // LIKE %;value
                    )));
            default:
                return -1;
        }
    }

    /**
     * A string literal of a JMS message selector (SQL 92): its quotes are doubled.
     */
    private static String quote(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    /**
     * The value matched as is in a LIKE pattern: its wildcards, and the escape character itself, are escaped.
     */
    private static String escapeLikePattern(String value) {
        return value.replace(LIKE_ESCAPE_CHARACTER, LIKE_ESCAPE_CHARACTER + LIKE_ESCAPE_CHARACTER)
            .replace("%", LIKE_ESCAPE_CHARACTER + "%")
            .replace("_", LIKE_ESCAPE_CHARACTER + "_");
    }

    @Override
    @SuppressWarnings("unchecked")
    public MailQueueIterator browse() throws MailQueueException {
        Session session = null;
        QueueBrowser browser = null;
        try {
            session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
            browser = session.createBrowser(session.createQueue(queueName.asString()));
            Enumeration<Message> messages = browser.getEnumeration();
            return new BrowsingMailQueueIterator(session, browser, messages);
        } catch (Exception e) {
            closeBrowser(browser);
            closeSession(session);

            LOGGER.error("Unable to browse queue {}", queueName, e);
            throw new MailQueueException("Unable to browse queue " + queueName.asString(), e);
        }
    }

    private final class BrowsingMailQueueIterator implements MailQueueIterator {
        private final Session session;
        private final QueueBrowser browser;
        private final Enumeration<Message> messages;
        private final List<Mail> mails = new ArrayList<>();

        private BrowsingMailQueueIterator(Session session, QueueBrowser browser, Enumeration<Message> messages) {
            this.session = session;
            this.browser = browser;
            this.messages = messages;
        }

        @Override
        public void remove() {
            throw new UnsupportedOperationException("Read-only");
        }

        @Override
        public MailQueueItemView next() {
            while (hasNext()) {
                try {
                    Message m = messages.nextElement();
                    Mail mail = createMail(m);
                    mails.add(mail);
                    return new DefaultMailQueueItemView(mail, nextDeliveryDate(m));
                } catch (MessagingException | JMSException e) {
                    LOGGER.error("Unable to browse queue", e);
                }
            }

            throw new NoSuchElementException();
        }

        @Override
        public boolean hasNext() {
            return messages.hasMoreElements();
        }

        @Override
        public void close() {
            // Those mails were created for this iterator, and nobody else releases them
            mails.forEach(LifecycleUtil::dispose);
            mails.clear();
            closeBrowser(browser);
            closeSession(session);
        }

        private ZonedDateTime nextDeliveryDate(Message m) throws JMSException {
            long nextDeliveryTimestamp = m.getLongProperty(JAMES_NEXT_DELIVERY);
            return Instant.ofEpochMilli(nextDeliveryTimestamp).atZone(ZoneId.systemDefault());
        }
    }

    @Override
    public void dispose() {
        try {
            connection.close();
        } catch (JMSException e) {
            LOGGER.error("Error while closing session", e);
        }
    }
    
}
