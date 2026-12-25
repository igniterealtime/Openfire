package org.jivesoftware.util.cache.lock;

import com.google.common.annotations.VisibleForTesting;
import org.jivesoftware.util.cache.Cache;

import javax.annotation.Nonnull;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

public class LocalLock implements Lock
{
    /**
     * Keep track of the locks that are currently being used.
     */
    private static final Map<CacheKey, LockAndCount> locks = new ConcurrentHashMap<>();

    private final CacheKey key;

    public static LocalLock getLock(Object key, Cache cache) {
        return new LocalLock(CacheKey.createCacheKey(cache, key));
    }

    LocalLock(CacheKey key)
    {
        this.key = key;
    }

    @Override
    public void lock()
    {
        acquireLock(key);
    }

    @Override
    public void unlock()
    {
        releaseLock(key);
    }

    @Override
    public void lockInterruptibly() throws InterruptedException
    {
        ReentrantLock lock = lookupLockForAcquire(key);
        boolean acquired = false;
        try {
            lock.lockInterruptibly();
            acquired = true;
        } finally {
            if (!acquired) {
                lookupLockForRelease(key); // Not acquired: undo the count of this attempt, or the lock is never forgotten.
            }
        }
    }

    @Nonnull
    @Override
    public Condition newCondition()
    {
        ReentrantLock lock = lookupLockForAcquire(key);
        return lock.newCondition();
    }

    @Override
    public boolean tryLock()
    {
        ReentrantLock lock = lookupLockForAcquire(key);
        final boolean acquired = lock.tryLock();
        if (!acquired) {
            lookupLockForRelease(key); // Not acquired: undo the count of this attempt, or the lock is never forgotten.
        }
        return acquired;
    }

    @Override
    public boolean tryLock(long time, @Nonnull TimeUnit unit) throws InterruptedException
    {
        ReentrantLock lock = lookupLockForAcquire(key);
        boolean acquired = false;
        try {
            acquired = lock.tryLock(time, unit);
            return acquired;
        } finally {
            if (!acquired) {
                lookupLockForRelease(key); // Not acquired: undo the count of this attempt, or the lock is never forgotten.
            }
        }
    }

    /**
     * Returns whether a lock for the provided key of the provided cache is held, or is being acquired.
     *
     * @param key the key of the lock.
     * @param cache the cache of the lock.
     * @return true if this class keeps track of such a lock.
     */
    @VisibleForTesting
    static boolean isTracked(Object key, Cache cache) {
        return locks.containsKey(CacheKey.createCacheKey(cache, key));
    }

    @SuppressWarnings( "LockAcquiredButNotSafelyReleased" )
    private void acquireLock(CacheKey key) {
        ReentrantLock lock = lookupLockForAcquire(key);
        lock.lock();
    }

    private void releaseLock(CacheKey key) {
        ReentrantLock lock = lookupLockForRelease(key);
        lock.unlock();
    }

    private ReentrantLock lookupLockForAcquire(CacheKey mutex) {
        synchronized(mutex) {
            LockAndCount lac = locks.get(mutex);
            if (lac == null) {
                lac = new LockAndCount(new ReentrantLock());
                lac.count = 1;
                locks.put(mutex, lac);
            }
            else {
                lac.count++;
            }

            return lac.lock;
        }
    }

    private ReentrantLock lookupLockForRelease(CacheKey mutex) {
        synchronized(mutex) {
            LockAndCount lac = locks.get(mutex);
            if (lac == null) {
                throw new IllegalStateException("No lock found for object " + mutex);
            }

            if (lac.count <= 1) {
                locks.remove(mutex);
            }
            else {
                lac.count--;
            }

            return lac.lock;
        }
    }
}
