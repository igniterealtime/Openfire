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

import org.xmpp.packet.IQ;
import org.xmpp.packet.PacketError;

import javax.annotation.Nonnull;
import java.util.function.Consumer;

/**
 * The answer to a moderator's request that kicks occupants known through other rooms of a federated room (XEP-0289,
 * R88). Such a kick is relayed to the occupant's room, and XEP-0045 section 8.2 informs the moderator of success only
 * once the occupant has left: the answer is sent when every kick that the request relayed has been carried out, or
 * with 'not-allowed' as soon as one of them is refused, is not reported within the link timeout, or can no longer be
 * carried out.
 *
 * The request handler creates the answer, the kicks that it relays wait on it, and the handler releases it once it has
 * handled every item of the request. An answer that no kick waits on is sent at its release. Each answer is sent once.
 *
 * @author Matthew Vivian
 */
public final class FMUCKickAnswer
{
    private final IQ reply;
    private final Consumer<IQ> router;
    private int awaited;
    private boolean released;
    private boolean sent;

    /**
     * Creates the answer to a request.
     *
     * @param reply the reply to the request, a result unless an item of the request failed.
     * @param router sends the reply.
     */
    FMUCKickAnswer( @Nonnull final IQ reply, @Nonnull final Consumer<IQ> router )
    {
        this.reply = reply;
        this.router = router;
    }

    /**
     * Records that a relayed kick waits on this answer.
     */
    synchronized void await()
    {
        awaited++;
    }

    /**
     * Records that a relayed kick that waits on this answer was carried out: its occupant left. The answer is sent
     * when it was released and no other kick waits on it.
     */
    void carriedOut()
    {
        final boolean send;
        synchronized ( this ) {
            awaited--;
            send = released && awaited == 0 && !sent;
            sent |= send;
        }
        if ( send ) {
            router.accept( reply );
        }
    }

    /**
     * Records that a relayed kick that waits on this answer was not carried out. The answer is sent at once with
     * 'not-allowed', unless it was sent already.
     */
    void notCarriedOut()
    {
        final boolean send;
        synchronized ( this ) {
            awaited--;
            send = !sent;
            sent = true;
        }
        if ( send ) {
            reply.setError( PacketError.Condition.not_allowed );
            router.accept( reply );
        }
    }

    /**
     * Records that every item of the request was handled. The answer is sent now when no relayed kick waits on it, or
     * when an item of the request failed; otherwise it is sent once the kicks that wait on it are settled.
     */
    void release()
    {
        final boolean send;
        synchronized ( this ) {
            released = true;
            send = !sent && ( awaited == 0 || reply.getType() == IQ.Type.error );
            sent |= send;
        }
        if ( send ) {
            router.accept( reply );
        }
    }

    /**
     * Records that the request is answered elsewhere, as when handling it failed: the answer is never sent.
     */
    synchronized void discard()
    {
        released = true;
        sent = true;
    }

    /**
     * Returns whether the answer was sent.
     *
     * @return true once it was sent.
     */
    synchronized boolean isSent()
    {
        return sent;
    }
}
