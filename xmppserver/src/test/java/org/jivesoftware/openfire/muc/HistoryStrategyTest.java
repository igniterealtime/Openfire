/*
 * Copyright (C) 2021-2026 Ignite Realtime Foundation. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jivesoftware.openfire.muc;

import org.jivesoftware.util.StringUtils;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.ListIterator;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests that verify the implementation of {@link HistoryStrategy}.
 *
 * @author Guus der Kinderen, guus.der.kinderen@gmail.com
 */
public class HistoryStrategyTest
{
    /**
     * Asserts that when a populated instance of HistoryStrategy is serialized and the resulting data deserialized again, an
     * instance results that is equal to the original input.
     */
    @Test
    public void testExternalizedEquals() throws Exception
    {
        // Setup test fixture.
        final HistoryStrategy input = dummyHistoryStrategy();
        populateField(input, "parent", dummyHistoryStrategy()); // Use another instance as the parent for our input instance.

        // Execute system under test.
        final byte[] serialized;
        try (final ByteArrayOutputStream baos = new ByteArrayOutputStream();
             final ObjectOutputStream oos = new ObjectOutputStream(baos) ) {
            oos.writeObject(input);
            serialized = baos.toByteArray();
        }

        final Object result;
        try (final ByteArrayInputStream bais = new ByteArrayInputStream(serialized);
             final ObjectInputStream ois = new ObjectInputStream(bais)) {
            result = ois.readObject();
        }

        // Verify results.
        assertNotNull(result);
        assertTrue(result instanceof HistoryStrategy);
        assertEquals(input, result);
        assertEquals(input.getType(), ((HistoryStrategy) result).getType());
        assertEquals(input.getMaxNumber(), ((HistoryStrategy) result).getMaxNumber());

        final AbstractList<String> inputMessageTextHistory = new ArrayList<>();
        final ListIterator<Message> inputReverseMessageHistory = input.getReverseMessageHistory();
        while(inputReverseMessageHistory.hasNext()) {
            inputMessageTextHistory.add(inputReverseMessageHistory.next().toXML());
        }

        final AbstractList<String> resultMessageTextHistory = new ArrayList<>();
        final ListIterator<Message> resultReverseMessageHistory = input.getReverseMessageHistory();
        while(resultReverseMessageHistory.hasNext()) {
            resultMessageTextHistory.add(resultReverseMessageHistory.next().toXML());
        }

        assertEquals(inputMessageTextHistory, resultMessageTextHistory);
    }

    public static <E> void populateField(final E object, final String fieldName, final Object value) throws NoSuchFieldException, IllegalAccessException {
        final Field field = object.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        try {
            field.set(object, value);
        } finally {
            field.setAccessible(false);
        }
    }

    /**
     * Returns a randomly populated HistoryStrategy instance (that has no parent).
     *
     * @return a HistoryStrategy instance.
     */
    public static HistoryStrategy dummyHistoryStrategy() throws NoSuchFieldException, IllegalAccessException
    {
        final Message h1 = new Message();
        h1.setFrom(new JID("test" + StringUtils.randomString(4) + "@example.org"));
        h1.setTo(new JID("foo" + StringUtils.randomString(4) + "@example.org"));
        h1.setType(Message.Type.groupchat);
        h1.setBody("This is a historic message that is used in a unit test. Some random value to make text unique: " + StringUtils.randomString(10) );
        h1.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", "2");

        final Message h2 = new Message();
        h2.setFrom(new JID("bar" + StringUtils.randomString(4) + "@example.org"));
        h2.setTo(new JID("foobar" +StringUtils.randomString(4)+ "@example.org"));
        h2.setType(Message.Type.groupchat);
        h2.setBody("This is another historic message that is used in a unit test. Some random value to make text unique: " + StringUtils.randomString(10));
        h2.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", "1");

        final ConcurrentLinkedQueue<Message> history = new ConcurrentLinkedQueue<>();
        history.add(h1);
        history.add(h2);

        final Message subject = new Message();
        subject.setFrom(new JID("bar" + StringUtils.randomString(4) + "@example.org"));
        subject.setTo(new JID("foobar" +StringUtils.randomString(4)+ "@example.org"));
        subject.setType(Message.Type.groupchat);
        subject.setBody("This is a subject message that is used in a unit test. Some random value to make text unique: " + StringUtils.randomString(10));
        subject.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", "4");

        final HistoryStrategy result = new HistoryStrategy(); // Set all fields to a non-default value, for a more specific test!
        populateField(result, "type", HistoryStrategy.Type.all);
        populateField(result, "roomJID", new JID("test" + StringUtils.randomString(4) + "@example.org"));
        populateField(result, "maxNumber", new Random().nextInt(10000));
        populateField(result, "parent", null);
        populateField(result, "roomSubject", subject);
        populateField(result, "contextPrefix", "test prefix");
        populateField(result, "contextSubdomain", "test subdomain");
        history.forEach(result::addMessage);

        return result;
    }

    @Test
    public void testStampsOfOneTimeWrittenDifferentlyAreOrderedAsTimes()
    {
        // Arrange
        final Message whole = new Message();
        whole.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", "2026-01-01T00:00:00Z");
        final Message withFraction = new Message();
        withFraction.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", "2026-01-01T00:00:00.500Z");

        // Act
        final int result = new HistoryStrategy.MessageComparator().compare(whole, withFraction);

        // Assert
        assertTrue(result < 0, "a message stamped half a second earlier is ordered first, although its stamp sorts later as text");
    }

    @Test
    public void testOneTenthOfASecondIsLaterThanFiftyMilliseconds()
    {
        // Arrange
        final Message tenth = new Message();
        tenth.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", "2026-01-01T00:00:00.1Z");
        final Message fifty = new Message();
        fifty.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", "2026-01-01T00:00:00.050Z");

        // Act
        final int result = new HistoryStrategy.MessageComparator().compare(fifty, tenth);

        // Assert
        assertTrue(result < 0, "a fraction of one digit is a tenth of a second, so .050 comes before .1");
    }

    @Test
    public void testAStampThatIsNotATimeSortsConsistently()
    {
        // Arrange
        final Message time = new Message();
        time.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", "2026-01-01T00:00:00Z");
        final Message notATime = new Message();
        notATime.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", "1");
        final HistoryStrategy.MessageComparator comparator = new HistoryStrategy.MessageComparator();

        // Act
        final int forward = comparator.compare(time, notATime);
        final int backward = comparator.compare(notATime, time);

        // Assert
        assertAll(
            () -> assertTrue(forward < 0, "a message whose stamp is a time sorts before one whose stamp is not"),
            () -> assertEquals(-Integer.signum(forward), Integer.signum(backward), "comparing two messages either way gives opposite answers"));
    }

    @Test
    public void testAMessageIsOrderedByItsLastStampThatIsATime()
    {
        // Arrange: a message whose sender gave a delay that is not a time, followed by the one that the room added.
        final Message senderGaveNoTime = new Message();
        senderGaveNoTime.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", "1");
        senderGaveNoTime.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", "2026-01-01T00:00:00Z");
        final Message later = new Message();
        later.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", "2026-01-01T00:01:00Z");

        // Act
        final int result = new HistoryStrategy.MessageComparator().compare(senderGaveNoTime, later);

        // Assert
        assertTrue(result < 0, "a message is ordered by the room's stamp when an earlier delay is not a time, so that it does not displace a later message");
    }

    @Test
    public void testSortingReadsEachMessagesStampOnce()
    {
        // Arrange: messages out of order, two of one time (kept in the order held), and one without a stamp that is a time.
        final List<Message> messages = new ArrayList<>();
        final String[] stamps = {"2026-01-01T00:00:03Z", "1", "2026-01-01T00:00:01Z", "2026-01-01T00:00:02.000Z", "2026-01-01T00:00:02Z"};
        for (int i = 0; i < stamps.length; i++) {
            final Message message = new Message();
            message.setID("m" + i);
            message.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", stamps[i]);
            messages.add(message);
        }
        final int[] stampsRead = {0};
        final List<Message> counted = new AbstractList<>() {
            @Override public Message get(final int index) { return messages.get(index); }
            @Override public Message set(final int index, final Message element) { return messages.set(index, element); }
            @Override public int size() { return messages.size(); }
        };

        // Act
        HistoryStrategy.sortByStamp(counted, message -> { stampsRead[0]++; return HistoryStrategy.MessageComparator.keyOf(message); });

        // Assert
        final List<String> order = new ArrayList<>();
        messages.forEach(message -> order.add(message.getID()));
        assertAll(
            () -> assertEquals(List.of("m2", "m3", "m4", "m0", "m1"), order, "messages are ordered by time, those of one time in the order held, and a stamp that is not a time last"),
            () -> assertEquals(stamps.length, stampsRead[0], "each message's stamp is read once, not in every comparison"));
    }

    private static HistoryStrategy strategyKeeping(final int number)
    {
        final HistoryStrategy result = new HistoryStrategy(new JID("room" + StringUtils.randomString(8).toLowerCase() + "@conference.example.org"), null);
        result.setType(HistoryStrategy.Type.number);
        result.setMaxNumber(number);
        return result;
    }

    private static Message stamped(final String body, final String... stamps)
    {
        final Message message = new Message();
        message.setType(Message.Type.groupchat);
        message.setFrom(new JID("room@conference.example.org/Ada"));
        message.setBody(body);
        for (final String stamp : stamps) {
            message.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", stamp);
        }
        return message;
    }

    private static List<String> bodies(final HistoryStrategy strategy)
    {
        final List<String> result = new ArrayList<>();
        strategy.getMessageHistory().forEachRemaining(message -> result.add(message.getBody()));
        return result;
    }

    @Test
    public void testHistoryIsReplayedInStampOrderWhateverTheOrderHeld()
    {
        // Arrange: messages held out of time order, as they can be when they reach the history through a cluster.
        final HistoryStrategy strategy = strategyKeeping(10);
        strategy.addMessage(stamped("second", "2026-01-01T00:01:00Z"));
        strategy.addMessage(stamped("first", "2026-01-01T00:00:00Z"));

        // Act
        final List<String> result = bodies(strategy);

        // Assert
        assertEquals(List.of("first", "second"), result, "history must be replayed in the order of the messages' stamps");
    }

    @Test
    public void testReverseHistoryIsInStampOrderWhateverTheOrderHeld()
    {
        // Arrange: messages held out of time order, as they can be when they reach the history through a cluster.
        final HistoryStrategy strategy = strategyKeeping(10);
        strategy.addMessage(stamped("second", "2026-01-01T00:01:00Z"));
        strategy.addMessage(stamped("first", "2026-01-01T00:00:00Z"));

        // Act
        final List<String> result = new ArrayList<>();
        final ListIterator<Message> iterator = strategy.getReverseMessageHistory();
        while (iterator.hasPrevious()) {
            result.add(iterator.previous().getBody());
        }

        // Assert
        assertEquals(List.of("second", "first"), result, "history read backwards must start from the message with the latest stamp");
    }

    @Test
    public void testMergedMessageWithoutATimeDoesNotDisplaceOneWithATime()
    {
        // Arrange: a history that keeps one message, and holds one stamped with a time.
        final HistoryStrategy strategy = strategyKeeping(1);
        strategy.addMessage(stamped("held", "2026-01-01T00:00:00Z"));

        // Act
        strategy.mergeMessages(List.of(stamped("no time", "1")));

        // Assert
        assertEquals(List.of("held"), bodies(strategy), "a merged message with no stamp that is a time cannot be placed in the history, so it is not merged");
    }

    @Test
    public void testMergedMessageWhoseFirstStampIsNotATimeIsPlacedByTheNext()
    {
        // Arrange
        final HistoryStrategy strategy = strategyKeeping(1);
        strategy.addMessage(stamped("held", "2026-01-01T00:00:00Z"));

        // Act
        strategy.mergeMessages(List.of(stamped("later", "1", "2026-01-01T00:01:00Z")));

        // Assert
        assertEquals(List.of("later"), bodies(strategy), "a merged message is placed by its first stamp that is a time");
    }

    @Test
    public void testAMessageIsOrderedByTheRoomsStampNotOneThatItsSenderGave()
    {
        // Arrange: the sender backdated its message with a delay of its own, ahead of the one the room added last.
        final Message backdated = stamped("said second", "2020-01-01T00:00:00Z", "2026-01-01T00:02:00Z");
        final Message earlier = stamped("said first", "2026-01-01T00:01:00Z");

        // Act
        final int result = new HistoryStrategy.MessageComparator().compare(backdated, earlier);

        // Assert
        assertTrue(result > 0, "a message is ordered by the stamp that the room added, which comes last, not by one its sender gave");
    }

    @Test
    public void testMergeIsNotCachedWhenTheStoredHistoryCannotBeLoaded()
    {
        // Arrange: nothing is cached for the room, and without a running server its stored history cannot be loaded.
        final HistoryStrategy strategy = strategyKeeping(5);

        // Act
        strategy.mergeMessages(List.of(stamped("merged", "2026-01-01T00:00:00Z")));

        // Assert
        assertEquals(List.of(), bodies(strategy), "when the stored history cannot be loaded, merged messages must not be cached in its place, so that a later read loads it again");
    }
}
