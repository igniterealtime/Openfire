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
package org.jivesoftware.util;

import org.dom4j.Document;
import org.dom4j.DocumentException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the implementation of {@link SAXReaderUtil}
 *
 * @author Guus der Kinderen, guus.der.kinderen@gmail.com
 */
public class SAXReaderUtilTest
{
    /**
     * Asserts that XML text can be parsed when provided as a String.
     */
    @Test
    public void testString() throws Exception
    {
        // Setup test fixture.
        final String input = "<foo><bar>test</bar></foo>";

        // Execute system under test.
        final Document output = SAXReaderUtil.readDocument(input);

        // Verify result.
        assertNotNull(output);
        assertEquals("foo", output.getRootElement().getName());
        assertNotNull(output.getRootElement().element("bar"));
        assertEquals("test", output.getRootElement().elementText("bar"));
    }

    /**
     * Asserts that XML text can be parsed when provided as a Reader.
     */
    @Test
    public void testReader() throws Exception
    {
        // Setup test fixture.
        final Reader input = new StringReader("<foo><bar>test</bar></foo>");

        // Execute system under test.
        final Document output = SAXReaderUtil.readDocument(input);

        // Verify result.
        assertNotNull(output);
        assertEquals("foo", output.getRootElement().getName());
        assertNotNull(output.getRootElement().element("bar"));
        assertEquals("test", output.getRootElement().elementText("bar"));
    }

    /**
     * Asserts that XML text can be parsed when provided as an InputStream.
     */
    @Test
    public void testInputStream() throws Exception
    {
        // Setup test fixture.
        final InputStream input = new ByteArrayInputStream("<foo><bar>test</bar></foo>".getBytes(StandardCharsets.UTF_8));

        // Execute system under test.
        final Document output = SAXReaderUtil.readDocument(input);

        // Verify result.
        assertNotNull(output);
        assertEquals("foo", output.getRootElement().getName());
        assertNotNull(output.getRootElement().element("bar"));
        assertEquals("test", output.getRootElement().elementText("bar"));
    }

    /**
     * Without a ExecutorService, problems during parsing/reading data would cause a DocumentException. By executing
     * this implementation through a Callable, these Exceptions are wrapped in a ExecutorException. This test verifies
     * that a DocumentException, caused by a problem parsing XML, remains accessible through the ExecutorException that
     * is thrown.
     */
    @Test
    public void testDocumentException() throws Exception
    {
        // Setup test fixture.
        final InputStream input = new ByteArrayInputStream("this is not valid XML".getBytes(StandardCharsets.UTF_8));

        final ExecutionException result =
            assertThrows(ExecutionException.class, () -> SAXReaderUtil.readDocument(input), "An ExecutionException should have been thrown.");

        // Verify result.
        assertNotNull(result);
        assertNotNull(result.getCause());
        assertEquals(DocumentException.class, result.getCause().getClass());
    }

    /**
     * Verifies that documents that are parsed for code with a context class loader of its own, as plugins have, are
     * parsed on threads that do not use that class loader, also when the pool creates new threads for them.
     */
    @Test
    public void testParserThreadsDoNotUseContextClassLoaderOfCaller() throws Exception
    {
        // Setup test fixture.
        final int parseCount = 5; // More parses than threads are likely idle, so that the pool creates new threads.
        final CountDownLatch allReading = new CountDownLatch(parseCount);
        final CountDownLatch release = new CountDownLatch(1);
        final List<Future<Document>> results = new ArrayList<>();

        try (final URLClassLoader callerClassLoader = new URLClassLoader(new URL[0], SAXReaderUtilTest.class.getClassLoader())) {
            final Thread caller = new Thread(() -> {
                for (int i = 0; i < parseCount; i++) {
                    results.add(SAXReaderUtil.readDocumentAsync(new BlockingInputStream(allReading, release)));
                }
            });
            caller.setContextClassLoader(callerClassLoader);

            try {
                // Execute system under test.
                caller.start();
                caller.join(5000);

                // Verify result.
                assertFalse(caller.isAlive(), "Asking for the documents to be parsed should finish in time.");
                assertTrue(allReading.await(1, TimeUnit.MINUTES), "All documents should be parsed at the same time.");
                for (final Thread thread : Thread.getAllStackTraces().keySet()) {
                    if (thread.getName().startsWith("saxReaderUtil-")) {
                        assertNotSame(callerClassLoader, thread.getContextClassLoader(), "Thread " + thread.getName() + " should not use the context class loader of the code that asked for parsing.");
                    }
                }
            } finally {
                release.countDown();
            }
            for (final Future<Document> result : results) {
                assertNotNull(result.get(1, TimeUnit.MINUTES), "Each document should be parsed once its data is available.");
            }
        }
    }

    /**
     * An input stream that provides a small XML document, but only after it has been released.
     */
    private static class BlockingInputStream extends InputStream
    {
        private final CountDownLatch reading;
        private final CountDownLatch release;
        private final InputStream data = new ByteArrayInputStream("<a/>".getBytes(StandardCharsets.UTF_8));
        private boolean counted = false;

        /**
         * Creates a stream that counts down a latch when it is first read, and then waits for another latch.
         *
         * @param reading Counted down when the stream is first read.
         * @param release Waited for before any data is provided.
         */
        BlockingInputStream(final CountDownLatch reading, final CountDownLatch release)
        {
            this.reading = reading;
            this.release = release;
        }

        /**
         * Provides the next byte of the document, after waiting for the stream to be released.
         */
        @Override
        public int read() throws IOException
        {
            if (!counted) {
                counted = true;
                reading.countDown();
                try {
                    if (!release.await(1, TimeUnit.MINUTES)) {
                        throw new IOException("The stream was not released in time.");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting for the stream to be released.", e);
                }
            }
            return data.read();
        }
    }
}
