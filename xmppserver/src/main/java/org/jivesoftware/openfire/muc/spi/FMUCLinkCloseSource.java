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
package org.jivesoftware.openfire.muc.spi;

/**
 * Tells the FMUC rooms of one group chat service that a server-to-server session closed, so that a Federated room with
 * a peer on a domain that the session served probes the link at once (R58).
 *
 * The FMUC coordinator of the service creates one, starts it when the service is initialised and stops it when the
 * service shuts down. How a close is seen is left to the implementation: today it is
 * {@link FederationServerSessionListener}, which registers a close listener on the connection of every server session
 * that Openfire announces, because Openfire does not announce every session that ends. Should Openfire announce every
 * server session that ends, an implementation that listens for that announcement alone can take its place.
 *
 * @author Matthew Vivian
 */
interface FMUCLinkCloseSource
{
    /**
     * Starts telling the rooms of the service of closes.
     */
    void start();

    /**
     * Stops telling the rooms of the service of closes: the service shut down.
     */
    void stop();
}
