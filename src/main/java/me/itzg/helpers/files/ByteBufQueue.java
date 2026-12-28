package me.itzg.helpers.files;

import io.netty.buffer.ByteBuf;
import java.util.LinkedList;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Transfers ownership of retained buffers from the network consumer to the file writer.
 */
class ByteBufQueue {

    final Lock lock = new ReentrantLock();
    final Condition readyOrFinished = lock.newCondition();
    final LinkedList<ByteBuf> buffers = new LinkedList<>();
    boolean finished = false;

    public void add(ByteBuf buf) {
        lock.lock();
        try {
            if (finished) {
                // Once finished, the queue cannot take ownership of another retained buffer.
                buf.release();
            }
            else {
                buffers.add(buf);
            }
        } finally {
            readyOrFinished.signal();
            lock.unlock();
        }
    }

    public ByteBuf take() {
        while (true) {
            lock.lock();

            try {
                if (!buffers.isEmpty()) {
                    return buffers.removeFirst();
                }
                else if (finished) {
                    return null;
                }
                readyOrFinished.awaitUninterruptibly();
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Signals that the network consumer has stopped; the writer can still drain queued buffers.
     */
    public void finish() {
        lock.lock();
        try {
            finished = true;
            readyOrFinished.signal();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Called when the writer exits, including on failure, to release any remaining buffers.
     */
    public void discard() {
        lock.lock();
        try {
            finished = true;
            ByteBuf buf;
            while ((buf = buffers.poll()) != null) {
                buf.release();
            }
            readyOrFinished.signal();
        } finally {
            lock.unlock();
        }
    }
}
