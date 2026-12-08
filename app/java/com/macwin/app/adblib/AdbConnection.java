package com.macwin.app.adblib;

import java.io.Closeable;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.ConnectException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * This class represents an ADB connection.
 * @author Cameron Gutman
 */
public class AdbConnection implements Closeable {

    AdbChannel channel;

	/** The last allocated local stream ID. The ID
	 * chosen for the next stream will be this value + 1.
	 */
	private final AtomicInteger lastLocalId = new AtomicInteger();

	/**
	 * The backend thread that handles responding to ADB packets.
	 */
	private Thread connectionThread;
	
	/**
	 * Specifies whether a connect has been attempted
	 */
	private boolean connectAttempted;
	
	/**
	 * Specifies whether a CNXN packet has been received from the peer.
	 */
	private boolean connected;
	
	/**
	 * Specifies the maximum amount data that can be sent to the remote peer.
	 * This is only valid after connect() returns successfully.
	 */
	private int maxData;
	
	/**
	 * An initialized ADB crypto object that contains a key pair.
	 */
	private AdbCrypto crypto;

	/**
	 * Specifies whether this connection has already sent a signed token.
	 */
	private boolean sentSignature;
	
	/** 
	 * A hash map of our open streams indexed by local ID.
	 **/
	private ConcurrentHashMap<Integer, AdbStream> openStreams;
	
	/**
	 * Internal constructor to initialize some internal state
	 */
	private AdbConnection()
	{
		openStreams = new ConcurrentHashMap<Integer, AdbStream>();
		lastLocalId.set(0);
		connectionThread = createConnectionThread();
	}
	
	/**
	 * Creates a AdbConnection object associated with the socket and
	 * crypto object specified.
	 * @param channel The channel that the connection will use for communcation.
	 * @param crypto The crypto object that stores the key pair for authentication.
	 * @return A new AdbConnection object.
	 * @throws java.io.IOException If there is a socket error
	 */
	public static AdbConnection create(AdbChannel channel, AdbCrypto crypto) throws IOException
	{
		AdbConnection newConn = new AdbConnection();
		newConn.crypto = crypto;
		newConn.channel = channel;
		return newConn;
	}

	/**
	 * Creates a new connection thread.
	 * @return A new connection thread.
	 */
	private Thread createConnectionThread()
	{
		@SuppressWarnings("resource")
		final AdbConnection conn = this;
		return new Thread(new Runnable() {
			@Override
			public void run() {
				while (!connectionThread.isInterrupted())
				{
					try {
						/* Read and parse a message off the socket's input stream */
						AdbMessage msg = AdbMessage.parseAdbMessage(channel);

						/* Verify magic and checksum */
						if (!AdbProtocol.validateMessage(msg))
							continue;

						switch (msg.getCommand())
						{
						/* Stream-oriented commands */
						case AdbProtocol.CMD_OKAY:
						case AdbProtocol.CMD_WRTE:
						case AdbProtocol.CMD_CLSE:
							/* We must ignore all packets when not connected */
							if (!conn.connected)
								continue;

							/* Get the stream object corresponding to the packet */
							AdbStream waitingStream = openStreams.get(msg.getArg1());
							if (waitingStream == null)
								continue;

							synchronized (waitingStream) {
								if (msg.getCommand() == AdbProtocol.CMD_OKAY)
								{
									/* We're ready for writes */
									waitingStream.updateRemoteId(msg.getArg0());
									waitingStream.readyForWrite();

									/* Unwait an open/write */
									waitingStream.notify();
								}
								else if (msg.getCommand() == AdbProtocol.CMD_WRTE)
								{
									/* Got some data from our partner */
									waitingStream.addPayload(msg.getPayload());

									/* Tell it we're ready for more */
									waitingStream.sendReady();
								}
								else if (msg.getCommand() == AdbProtocol.CMD_CLSE)
								{
                                        // 记录对端主动关闭的流及协议 ID。它能区分“手机先关服务流”与
                                        // “宿主先 close transport 导致 EOF”；否则上层只看到相同的 EOF。
                                        android.util.Log.w("MacDesk", "adb: peer CLSE local=" + msg.getArg1()
                                                + " remote=" + msg.getArg0() + " service="
                                                + waitingStream.getDestination());
									/* He doesn't like us anymore :-( */
									conn.openStreams.remove(msg.getArg1());

									/* Notify readers and writers */
									waitingStream.notifyClose();
								}
							}

							break;

						case AdbProtocol.CMD_AUTH:

							AdbMessage packet;

							if (msg.getArg0() == AdbProtocol.AUTH_TYPE_TOKEN)
							{
								/* This is an authentication challenge */
								if (conn.sentSignature)
								{
									/* We've already tried our signature, so send our public key */
									packet = AdbProtocol.generateAuth(AdbProtocol.AUTH_TYPE_RSA_PUBLIC,
                                            conn.crypto.getAdbPublicKeyPayload());
								}
								else
								{
									/* We'll sign the token */
									packet = AdbProtocol.generateAuth(AdbProtocol.AUTH_TYPE_SIGNATURE,
                                            conn.crypto.signAdbTokenPayload(msg.getPayload()));
									conn.sentSignature = true;
								}

								/* Write the AUTH reply */
								conn.channel.writex(packet);
							}
							break;

						case AdbProtocol.CMD_CNXN:
							synchronized (conn) {
								/* We need to store the max data size */
								conn.maxData = msg.getArg1();

								/* Mark us as connected and unwait anyone waiting on the connection */
								conn.connected = true;
								conn.notifyAll();
							}
							break;

						default:
							/* Unrecognized packet, just drop it */
							break;
						}
					} catch (Exception e) {
						/* The cleanup is taken care of by a combination of this thread
						 * and close() */
                        android.util.Log.e("MacDesk", "adb: reader 退出异常 connected="
                                + conn.connected + " streams=" + openStreams.size(), e);
                        e.printStackTrace();
                        break;
					}
				}

				/* This thread takes care of cleaning up pending streams */
				synchronized (conn) {
					cleanupStreams();
					// [MacDesk 补充] 读线程退出 = 连接已死。上游只把 connectAttempted 置 false、
					// 却把 connected 留在 true，于是 isOpen() 一直假阳性，后续 open() 抛的也是
					// 令人误解的 IllegalStateException("connect() must be called first")。
					conn.connected = false;
					conn.notifyAll();
					conn.connectAttempted = false;
				}
			}
		});
	}

	/**
	 * Gets the max data size that the remote client supports.
	 * A connection must have been attempted before calling this routine.
	 * This routine will block if a connection is in progress.
	 * @return The maximum data size indicated in the connect packet.
	 * @throws InterruptedException If a connection cannot be waited on.
	 * @throws java.io.IOException if the connection fails
	 */
	public int getMaxData() throws InterruptedException, IOException
	{
		if (!connectAttempted)
			throw new IllegalStateException("connect() must be called first");

		synchronized (this) {
			/* Block if a connection is pending, but not yet complete */
			if (!connected)
				wait();

			if (!connected) {
				throw new IOException("Connection failed");
			}
		}

		return maxData;
	}

	/**
	 * Connects to the remote device. This routine will block until the connection
	 * completes.
	 * @throws java.io.IOException If the socket fails while connecting
	 * @throws InterruptedException If we are unable to wait for the connection to finish
	 */
	public void connect() throws IOException, InterruptedException
	{
		connect(0L);
	}

	/**
	 * [MacDesk 补充] 带超时的 connect。
	 *
	 * <p>为什么必须加：上游的 {@code connect()} 是 {@code wait()} 无超时的 —— 对端 adbd 不回声时
	 * （实测 Redmi K40 写 CNXN 后 0 字节）它会**永久挂死**，而本仓需要“连接有上限 + 可判故障”：
	 * 超时后必须把异常回给上层（消息里带“等包头首字节超时”，DeviceRegistry 的静默熔断靠它识别），
	 * 并关掉 channel，避免残留的读线程继续写一个没人读的端点。
	 *
	 * @param timeoutMs >0 等待握手完成的上限；0 = 上游行为（不超时）
	 */
	public void connect(long timeoutMs) throws IOException, InterruptedException
	{
		if (connected)
			throw new IllegalStateException("Already connected");

		/* Write the CONNECT packet */
		channel.writex(AdbProtocol.generateConnect());

		/* Start the connection thread to respond to the peer */
		connectAttempted = true;
		connectionThread.start();

		/* Wait for the connection to go live */
		synchronized (this) {
			if (!connected)
				wait(timeoutMs);

			if (!connected) {
				if (timeoutMs > 0L) {
					// 先把读线程收掉/关掉通道，否则它会继续在读一个永远不来数据的端点
					closeQuietly();
					throw new IOException("等包头首字节超时 " + timeoutMs + "ms（对端 adbd 没有回应）");
				}
				throw new IOException("Connection failed");
			}
		}
	}

	/** [MacDesk 补充] 握手是否已经完成。 */
	public boolean isConnected()
	{
		return connected;
	}

	/** [MacDesk 补充] 收尾：不抛异常地关掉通道（供超时路径用）。 */
	private void closeQuietly()
	{
		try {
			if (connectionThread != null) connectionThread.interrupt();
		} catch (Throwable ignore) {}
		try {
			if (channel != null) channel.close();
		} catch (Throwable ignore) {}
	}

	/**
	 * Opens an AdbStream object corresponding to the specified destination.
	 * This routine will block until the connection completes.
	 * @param destination The destination to open on the target
	 * @return AdbStream object corresponding to the specified destination
	 * @throws java.io.UnsupportedEncodingException If the destination cannot be encoded to UTF-8
	 * @throws java.io.IOException If the stream fails while sending the packet
	 * @throws InterruptedException If we are unable to wait for the connection to finish
	 */
	public AdbStream open(String destination) throws UnsupportedEncodingException, IOException, InterruptedException
	{
		return open(destination, 0L);
	}

	/**
	 * [MacDesk 补充] 带超时的 open。
	 *
	 * <p>为什么必须加：上游 {@code open()} 是 {@code stream.wait()} 无超时的 —— adbd 不回 A_OKAY
	 * （命令卡住 / 对端异常）时调用线程会永久挂死；本仓的控制面（AdbSync / RemoteDeployer）
	 * 每一条命令都必须有上限，否则探针自己会卡死。
	 *
	 * @param timeoutMs >0 等 A_OKAY 的上限；0 = 上游行为（不超时）
	 */
	public AdbStream open(String destination, long timeoutMs) throws UnsupportedEncodingException, IOException, InterruptedException
	{
		int localId = lastLocalId.incrementAndGet();

		if (!connectAttempted)
			throw new IllegalStateException("connect() must be called first");

		/* Wait for the connect response */
		synchronized (this) {
			if (!connected)
				wait();

			if (!connected) {
				throw new IOException("Connection failed");
			}
		}

		/* Add this stream to this list of half-open streams */
		AdbStream stream = new AdbStream(this, localId, destination);
		openStreams.put(localId, stream);

		/* Send the open */
		channel.writex(AdbProtocol.generateOpen(localId, destination));

		/* Wait for the connection thread to receive the OKAY */
		synchronized (stream) {
			stream.wait(timeoutMs);
		}

		/* Check if the open was rejected.
		 *
		 * [MacDesk 修正] 上游这里只看 isClosed()，会把**短命命令的正常收尾**误判成"被拒绝"：
		 * adbd 对 `shell:chmod …` 这类命令是 OKAY → WRTE → CLSE 连着发的，等我们被唤醒时
		 * 流已经关闭了，但它是成功执行完才关的。真正的拒绝只会以 CLSE(arg0=0) 出现，
		 * 也就是从来没拿到过对端 id —— 用 remoteId 判才有区分度。
		 * 实测（模拟器 10.20.15.242:6555）：修之前连续开几次 shell 流就必然误报
		 * "Stream open actively rejected by remote peer"，修后正常。 */
		if (stream.isClosed() && stream.getRemoteId() <= 0)
			throw new ConnectException("Stream open actively rejected by remote peer");

		/* [MacDesk] 超时（既不是 OKAY 也不是 CLSE）：把这条半开流从表里摘掉再报错 */
		if (timeoutMs > 0L && !stream.writeReadyFlag() && stream.getRemoteId() <= 0) {
			openStreams.remove(localId);
			throw new IOException("A_OPEN 等 A_OKAY 超时 " + timeoutMs + "ms service=" + destination);
		}

		/* We're fully setup now */
		return stream;
	}

	/**
	 * This function terminates all I/O on streams associated with this ADB connection
	 */
	private void cleanupStreams() {
		/* Close all streams on this connection */
		for (AdbStream s : openStreams.values()) {
			/* We handle exceptions for each close() call to avoid
			 * terminating cleanup for one failed close(). */
			try {
				s.close();
			} catch (IOException e) {}
		}

		/* No open streams anymore */
		openStreams.clear();
	}

	/** This routine closes the Adb connection and underlying socket
	 * @throws java.io.IOException if the socket fails to close
	 */
	@Override
	public void close() throws IOException {
		/* If the connection thread hasn't spawned yet, there's nothing to do */
		if (connectionThread == null)
			return;
		
		/* Closing the channel will kick the connection thread */
		channel.close();

		/* Wait for the connection thread to die */
		connectionThread.interrupt();
		try {
			connectionThread.join();
		} catch (InterruptedException e) { }
	}
}
