/*
 * Copyright (C) 2026 Ignite Realtime Foundation. All rights reserved.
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

import org.junit.jupiter.api.function.Executable;

import java.security.Provider;
import java.security.Security;

import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Runs test code while no Bouncy Castle provider is registered, as on a JVM that offers only the JDK's own providers or
 * a FIPS-validated provider.
 *
 * Construct the class under test before calling {@link #run(Executable)}, so that any Bouncy Castle registration in its
 * constructor has already happened. The provider is restored at its original position afterwards. Surefire runs each
 * test class in its own JVM, so other test classes are not affected.
 *
 * @author Carsten Piepel
 */
final class WithoutBouncyCastle
{
    private static final String PROVIDER_NAME = "BC";

    private WithoutBouncyCastle() {}

    static void run(final Executable executable) throws Throwable
    {
        final Provider[] providers = Security.getProviders();
        Provider bouncyCastle = null;
        int position = -1;
        for (int i = 0; i < providers.length; i++) {
            if (PROVIDER_NAME.equals(providers[i].getName())) {
                bouncyCastle = providers[i];
                position = i + 1; // Provider positions are 1-based.
            }
        }

        Security.removeProvider(PROVIDER_NAME);
        try {
            assertNull(Security.getProvider(PROVIDER_NAME), "The Bouncy Castle provider is expected to be unregistered before the test code runs.");
            executable.execute();
            assertNull(Security.getProvider(PROVIDER_NAME), "The test code is not expected to register the Bouncy Castle provider again.");
        } finally {
            if (bouncyCastle != null && Security.getProvider(PROVIDER_NAME) == null) {
                Security.insertProviderAt(bouncyCastle, position);
            }
        }
    }
}
