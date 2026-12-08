package com.macwin.app.adblib;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * This class provides an abstraction for the ADB message format.
 * @author Cameron Gutman
 */
public class AdbMessage {
    private ByteBuffer mMessageBuffer;

    private byte[] payload;

    private AdbMessage() {}

    // sets the fields in the command header
    public AdbMessage (int command, int arg0, int arg1, byte[] data) {
        mMessageBuffer = ByteBuffer.allocate(AdbProtocol.ADB_HEADER_LENGTH).order(ByteOrder.LITTLE_ENDIAN);
        mMessageBuffer.putInt(0, command);
        mMessageBuffer.putInt(4, arg0);
        mMessageBuffer.putInt(8, arg1);
        mMessageBuffer.putInt(12, (data == null ? 0 : data.length));
        mMessageBuffer.putInt(16, (data == null ? 0 : checksum(data)));
        mMessageBuffer.putInt(20, command ^ 0xFFFFFFFF);

        payload = data;

    }

    public AdbMessage(int command, int arg0, int arg1) {
        this(command, arg0, arg1, (byte[]) null);
    }

    /**
     * Read and parse an ADB message from the supplied input stream.
     * This message is NOT validated.
     * @param in InputStream object to read data from
     * @return An AdbMessage object represented the message read
     * @throws java.io.IOException If the stream fails while reading
     */
    public static AdbMessage parseAdbMessage(AdbChannel in) throws IOException {
        AdbMessage msg = new AdbMessage();
        ByteBuffer packet = ByteBuffer.allocate(AdbProtocol.ADB_HEADER_LENGTH).order(ByteOrder.LITTLE_ENDIAN);

		/* Read the header first */
        in.readx(packet.array(), AdbProtocol.ADB_HEADER_LENGTH);

        msg.mMessageBuffer = packet;

		/* If there's a payload supplied, read that too */
        if (msg.getPayloadLength() != 0) {
            // [MacDesk 补充] 长度上限校验。上游这里直接 new byte[len]，帧一旦错位
            // （多线程写互相插队 / 对端异常）就会拿垃圾当长度 —— 真机实测直接
            // OutOfMemoryError(Failed to allocate a 796309408 byte allocation) 把 App 干掉。
            // adb 的 A_WRTE 载荷不会超过对端 maxdata（我们announce 4096，adbd 最大 256KB），
            // 这里给 4MB 上限：越界就当成帧错位，抛 IOException 让上层重连。
            long len = msg.getPayloadLength();
            if (len < 0 || len > 4L * 1024 * 1024) {
                throw new IOException("adb 帧错位：payloadLength=" + len
                        + "（上限 4MB） command=0x" + Integer.toHexString(msg.getCommand())
                        + " arg0=" + msg.getArg0() + " arg1=" + msg.getArg1()
                        + " checksum=0x" + Integer.toHexString(msg.getChecksum())
                        + " magic=0x" + Integer.toHexString(msg.getMagic()));
            }
            msg.setPayload(new byte[(int) len]);
            in.readx(msg.getPayload(), (int) len);
        }

        return msg;
    }

    /**
     * This function performs a checksum on the ADB payload data.
     * @param payload Payload to checksum
     * @return The checksum of the payload
     */
    public static int checksum(byte[] payload)
    {
        int checksum = 0;

        for (byte b : payload)
        {
			/* We have to manually "unsign" these bytes because Java sucks */
            if (b >= 0)
                checksum += b;
            else
                checksum += b+256;
        }

        return checksum;
    }


    /** The command field of the message */
    public int getCommand() {
        return mMessageBuffer.getInt(0);
    }

    /** The arg0 field of the message */
    public int getArg0() {
        return mMessageBuffer.getInt(4);
    }

    /** The arg1 field of the message */
    public int getArg1() {
        return mMessageBuffer.getInt(8);
    }

    /** The payload length field of the message */
    public int getPayloadLength() {
        return mMessageBuffer.getInt(12);
    }

    /** The checksum field of the message */
    public int getChecksum() {
        return mMessageBuffer.getInt(16);
    }

    /** The magic field of the message */
    public int getMagic() {
        return mMessageBuffer.getInt(20);
    }

    public byte[] getMessage() {
        return mMessageBuffer.array();
    }

    /** The payload of the message */
    public byte[] getPayload() {
        return payload;
    }

    public void setPayload(byte[] payload) {
        this.payload = payload;
    }
}