package com.macwin.app.adblib;

import java.io.Closeable;
import java.io.IOException;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * This class abstracts the underlying ADB streams
 * @author Cameron Gutman
 */
public class AdbStream implements Closeable {
	
	/** The AdbConnection object that the stream communicates over */
	private AdbConnection adbConn;
	
	/** The local ID of the stream */
	private int localId;

    /** Adb service string, retained for identifying peer-side closes in diagnostics. */
    private final String destination;
	
	/** The remote ID of the stream */
	private int remoteId;
	
	/** Indicates whether a write is currently allowed */
	private AtomicBoolean writeReady;
	
	/** A queue of data from the target's write packets */
	private Queue<byte[]> readQueue;
	
	/** Indicates whether the connection is closed already */
	private boolean isClosed;

    /** [MacDesk 补充] 等 A_OKAY 的上限（见 write()）。可用 property 覆盖，便于真机 A/B。 */
    private static final long WRITE_ACK_TIMEOUT_MS = ackTimeoutMs();

    private static long ackTimeoutMs() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getMethod("get", String.class, String.class);
            int v = Integer.parseInt(String.valueOf(get.invoke(null, "debug.macdesk.adb_ack_ms", "15000")).trim());
            return v >= 1000 ? v : 15000L;
        } catch (Throwable t) {
            return 15000L;
        }
    }
	
	/**
	 * Creates a new AdbStream object on the specified AdbConnection
	 * with the given local ID.
	 * @param adbConn AdbConnection that this stream is running on
	 * @param localId Local ID of the stream
	 */
	public AdbStream(AdbConnection adbConn, int localId, String destination)
	{
		this.adbConn = adbConn;
		this.localId = localId;
        this.destination = destination;
		this.readQueue = new ConcurrentLinkedQueue<byte[]>();
		this.writeReady = new AtomicBoolean(false);
		this.isClosed = false;
	}
	
	/**
	 * Called by the connection thread to indicate newly received data.
	 * @param payload Data inside the write message
	 */
	void addPayload(byte[] payload)
	{
		synchronized (readQueue) {
			readQueue.add(payload);
			readQueue.notifyAll();
		}
	}
	
	/**
	 * Called by the connection thread to send an OKAY packet, allowing the
	 * other side to continue transmission.
	 * @throws java.io.IOException If the connection fails while sending the packet
	 */
	void sendReady() throws IOException
	{
		/* Generate and send a READY packet */
        adbConn.channel.writex(AdbProtocol.generateReady(localId, remoteId));
	}

	/**
	 * Called by the connection thread to update the remote ID for this stream
	 * @param remoteId New remote ID
	 */
	void updateRemoteId(int remoteId)
	{
		this.remoteId = remoteId;
	}

	/**
	 * Called by the connection thread to indicate the stream is okay to send data.
	 */
	void readyForWrite()
	{
		writeReady.set(true);
	}

	/**
	 * Called by the connection thread to notify that the stream was closed by the peer.
	 */
	void notifyClose()
	{
		/* We don't call close() because it sends another CLOSE */
		isClosed = true;

		/* Unwait readers and writers */
		synchronized (this) {
			notifyAll();
		}
		synchronized (readQueue) {
			readQueue.notifyAll();
		}
	}

	/**
	 * Reads a pending write payload from the other side.
	 * @return Byte array containing the payload of the write
	 * @throws InterruptedException If we are unable to wait for data
	 * @throws java.io.IOException If the stream fails while waiting
	 */
	public byte[] read() throws InterruptedException, IOException {
		byte[] data = null;
		synchronized (readQueue) {
			/* Wait for the connection to close or data to be received */
			while (!isClosed && (data = readQueue.poll()) == null) {
				readQueue.wait();
			}


			if (isClosed) {
				throw new IOException("Stream closed");
			}
		}
		return data;
	}

	/**
	 * Sends a write packet with a given String payload.
	 * @param payload Payload in the form of a String
	 * @throws java.io.IOException If the stream fails while sending data
	 * @throws InterruptedException If we are unable to wait to send data
	 */
	public void write(String payload) throws IOException, InterruptedException {
		/* ADB needs null-terminated strings */
		write((payload + "\0").getBytes("UTF-8"));
	}

	/**
	 * Sends a write packet with a given byte array payload.
	 * @param payload Payload in the form of a byte array
	 * @throws java.io.IOException If the stream fails while sending data
	 * @throws InterruptedException If we are unable to wait to send data
	 */
	public void write(byte[] payload) throws IOException, InterruptedException
	{
        /* [MacDesk 补充] 等 A_OKAY 必须有上限。
         *
         * 上游这里是裸 wait()：对端（adbd）既不回 A_OKAY 也不回 A_CLSE 时永远挂死。
         * 真机实测（Xiaomi 15 Pro，2026-11-29 19:45）：CNXN 成功后发 `sync:` 的 A_OPEN，
         * adbd 再无任何字节返回（USB 侧 bytes 停在握手期的 1350），
         * 于是 pushDex 永久阻塞、DeviceLink.open() 永不返回 → 设备行一直显示"连接中"，
         * ANR trace 里就是 device-io 挂在 AdbStream.write 的 wait() 上。
         *
         * 15s 与握手超时同量级：正常 A_OKAY 是本机↔adbd 的微秒级往返，
         * 15s 收不到就说明这条流已经废了，必须让上层按失败处理（重连/报错）。 */
        long deadline = System.currentTimeMillis() + WRITE_ACK_TIMEOUT_MS;
        synchronized (this) {
			/* Make sure we're ready for a write */
            while (!isClosed && !writeReady.compareAndSet(true, false)) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0L) {
                    throw new IOException("等 A_OKAY 超时 " + WRITE_ACK_TIMEOUT_MS
                            + "ms local_id=" + localId + " remote_id=" + remoteId
                            + " service=" + destination
                            + "（对端没有再给写窗口：adbd 收下 A_OPEN 却没回 A_OKAY）");
                }
                wait(left);
            }

            if (isClosed) {
                throw new IOException("Stream closed");
            }
        }

		/* Generate a WRITE packet and send it */
        adbConn.channel.writex(AdbProtocol.generateWrite(localId, remoteId, payload));
	}

	/**
	 * Closes the stream. This sends a close message to the peer.
	 * @throws java.io.IOException If the stream fails while sending the close message.
	 */
	@Override
	public void close() throws IOException {
		synchronized (this) {
			/* This may already be closed by the remote host */
			if (isClosed)
				return;
			
			/* Notify readers/writers that we've closed */
			notifyClose();
		}

        adbConn.channel.writex(AdbProtocol.generateClose(localId, remoteId));
	}

	/** [MacDesk 补充] 是否已经收到 A_OKAY（= 可以写了）。给带超时的 open 判超时用。 */
	public boolean writeReadyFlag() {
		return writeReady.get();
	}

	/** [MacDesk 补充] 取本端流 id（日志/对账用）。 */
	public int getLocalId() {
		return localId;
	}

    /** Service requested when this stream was opened, for diagnostics. */
    public String getDestination() {
        return destination;
    }

	/** [MacDesk 补充] 取对端流 id（日志/对账用）。 */
	public int getRemoteId() {
		return remoteId;
	}

	/**
	 * Retreives whether the stream is closed or not
	 * @return True if the stream is close, false if not
	 */
	public boolean isClosed() {
		return isClosed;
	}
}
