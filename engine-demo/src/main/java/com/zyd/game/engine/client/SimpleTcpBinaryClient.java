package com.zyd.game.engine.client;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

public class SimpleTcpBinaryClient implements AutoCloseable {

	private final String ip;
	private final int port;
	private Socket socket = null;
	private DataOutputStream dos = null;
	private DataInputStream dis = null;

	public SimpleTcpBinaryClient(String ip, int port) {
		this.ip = ip;
		this.port = port;
	}

	public void connect() throws IOException {
		socket = new Socket();
		socket.connect(new InetSocketAddress(ip, port));
		dos = new DataOutputStream(socket.getOutputStream());
		dis = new DataInputStream(socket.getInputStream());
	}

	public void writeByteArray(byte[] byteArray) throws IOException {
		dos.writeInt(byteArray.length);
		dos.write(byteArray);
		dos.flush();
	}

	public byte[] readByteArray() throws IOException {
		int length = dis.readInt();
		byte[] byteArray = new byte[length];
		for (int off = 0; off < length;) {
			int k = dis.read(byteArray, off, length - off);
			if (k <= 0) {
				break;
			}
			off += k;
		}
		return byteArray;
	}

	@Override
	public void close() {
		if (dis != null) {
			try {
				dis.close();
			} catch (IOException e) {
			}
		}
		if (dos != null) {
			try {
				dos.close();
			} catch (IOException e) {
			}
		}
		if (socket != null) {
			try {
				socket.close();
			} catch (IOException e) {
			}
		}
	}

}
