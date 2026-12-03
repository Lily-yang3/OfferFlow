package dev.offerflow.assets;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import javax.imageio.ImageIO;

public final class SyntheticAssets {
	private SyntheticAssets() {}
	public static byte[] image(String format, int width, int height) throws Exception {
		var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
		var graphics = image.createGraphics();
		graphics.setColor(new java.awt.Color(38, 98, 70)); graphics.fillRect(0, 0, width, height); graphics.dispose();
		try (var output = new ByteArrayOutputStream()) {
			if (!ImageIO.write(image, format, output)) throw new IllegalStateException("Missing installed image writer");
			return output.toByteArray();
		}
	}
	public static byte[] wav() {
		var data = ByteBuffer.allocate(16_044).order(ByteOrder.LITTLE_ENDIAN);
		data.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(16_036)
			.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 1)
			.putInt(8000).putInt(16000).putShort((short) 2).putShort((short) 16)
			.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(16_000);
		for (int sample = 0; sample < 8000; sample++) data.putShort((short) (1200 * Math.sin(sample * Math.PI * 2 * 440 / 8000)));
		return data.array();
	}
	static Path padded(Path directory, String name, byte[] prefix, long bytes) throws Exception {
		if (bytes < prefix.length) throw new IllegalArgumentException("Fixture would truncate its signature");
		var path = directory.resolve(name);
		try (var channel = java.nio.channels.FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
			channel.write(ByteBuffer.wrap(prefix));
			channel.position(bytes - 1);
			channel.write(ByteBuffer.wrap(new byte[1]));
		}
		return path;
	}
	static Path wav(Path directory, long millis) throws Exception {
		var bytes = Math.toIntExact(millis * 16);
		var header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
		header.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(bytes + 36)
			.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 1)
			.putInt(8000).putInt(16000).putShort((short) 2).putShort((short) 16)
			.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(bytes);
		return padded(directory, "duration-" + millis + ".wav", header.array(), bytes + 44L);
	}
	static byte[] compressedPng(int width, int height) throws Exception {
		var compressed = new ByteArrayOutputStream();
		try (var deflater = new java.util.zip.DeflaterOutputStream(compressed)) {
			var row = new byte[width + 1];
			for (int index = 0; index < height; index++) deflater.write(row);
		}
		var bytes = new ByteArrayOutputStream();
		var output = new java.io.DataOutputStream(bytes);
		output.write(new byte[]{(byte)137,80,78,71,13,10,26,10});
		pngChunk(output, "IHDR", ByteBuffer.allocate(13).putInt(width).putInt(height)
			.put((byte)8).put((byte)0).put((byte)0).put((byte)0).put((byte)0).array());
		pngChunk(output, "IDAT", compressed.toByteArray());
		pngChunk(output, "IEND", new byte[0]);
		return bytes.toByteArray();
	}
	private static void pngChunk(java.io.DataOutputStream output, String name, byte[] data) throws Exception {
		var type = name.getBytes(StandardCharsets.US_ASCII);
		var crc = new java.util.zip.CRC32(); crc.update(type); crc.update(data);
		output.writeInt(data.length); output.write(type); output.write(data); output.writeInt((int) crc.getValue());
	}
	public static String sha256(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
	public static byte[] pdf(int pages, boolean encrypted, int drawings) throws Exception {
		var objects = new ArrayList<byte[]>();
		objects.add(ascii("<< /Type /Catalog /Pages 2 0 R >>"));
		var kids = new StringBuilder();
		for (int page = 0; page < pages; page++) kids.append(3 + 2 * page).append(" 0 R ");
		objects.add(ascii("<< /Type /Pages /Count " + pages + " /Kids [" + kids + "] >>"));
		var padding = HexFormat.of().parseHex("28bf4e5e4e758a4164004e56fffa01082e2e00b6d0683e802f0ca9fe6453697a");
		var id = HexFormat.of().parseHex("00112233445566778899aabbccddeeff");
		var ownerKey = Arrays.copyOf(md5(padded("synthetic-owner", padding)), 5);
		var owner = rc4(ownerKey, padded("synthetic-reader", padding));
		var keyInput = new ByteArrayOutputStream();
		keyInput.write(padded("synthetic-reader", padding)); keyInput.write(owner);
		keyInput.write(new byte[]{(byte)252, (byte)255, (byte)255, (byte)255}); keyInput.write(id);
		var fileKey = Arrays.copyOf(md5(keyInput.toByteArray()), 5);
		for (int page = 0; page < pages; page++) {
			var contentId = 4 + 2 * page;
			objects.add(ascii("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 300] /Resources << >> /Contents " + contentId + " 0 R >>"));
			var content = ascii("0.1 0.4 0.2 rg 10 10 200 200 re f\n".repeat(drawings));
			if (encrypted) {
				var seed = new ByteArrayOutputStream();
				seed.write(fileKey); seed.write(new byte[]{(byte)contentId, (byte)(contentId >> 8), (byte)(contentId >> 16), 0, 0});
				content = rc4(Arrays.copyOf(md5(seed.toByteArray()), 10), content);
			}
			var stream = new ByteArrayOutputStream();
			stream.write(ascii("<< /Length " + content.length + " >>\nstream\n")); stream.write(content); stream.write(ascii("\nendstream"));
			objects.add(stream.toByteArray());
		}
		if (encrypted) objects.add(ascii("<< /Filter /Standard /V 1 /R 2 /P -4 /O <" + HexFormat.of().formatHex(owner)
			+ "> /U <" + HexFormat.of().formatHex(rc4(fileKey, padding)) + "> >>"));
		var output = new ByteArrayOutputStream();
		output.write(ascii("%PDF-1.4\n"));
		var offsets = new ArrayList<Integer>();
		for (int index = 0; index < objects.size(); index++) {
			offsets.add(output.size()); output.write(ascii((index + 1) + " 0 obj\n")); output.write(objects.get(index)); output.write(ascii("\nendobj\n"));
		}
		var xref = output.size();
		output.write(ascii("xref\n0 " + (objects.size() + 1) + "\n0000000000 65535 f \n"));
		for (var offset : offsets) output.write(ascii(String.format(java.util.Locale.ROOT, "%010d 00000 n \n", offset)));
		var encryption = encrypted ? " /Encrypt " + objects.size() + " 0 R /ID [<" + HexFormat.of().formatHex(id) + "><" + HexFormat.of().formatHex(id) + ">]" : "";
		output.write(ascii("trailer\n<< /Size " + (objects.size() + 1) + " /Root 1 0 R" + encryption + " >>\nstartxref\n" + xref + "\n%%EOF\n"));
		return output.toByteArray();
	}
	private static byte[] ascii(String text) { return text.getBytes(StandardCharsets.US_ASCII); }
	private static byte[] md5(byte[] bytes) throws Exception { return MessageDigest.getInstance("MD5").digest(bytes); }
	private static byte[] rc4(byte[] key, byte[] input) throws Exception {
		var cipher = Cipher.getInstance("ARCFOUR"); cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "ARCFOUR")); return cipher.doFinal(input);
	}
	private static byte[] padded(String password, byte[] padding) {
		var output = new byte[32]; var bytes = ascii(password);
		System.arraycopy(bytes, 0, output, 0, bytes.length); System.arraycopy(padding, 0, output, bytes.length, 32 - bytes.length); return output;
	}
}
