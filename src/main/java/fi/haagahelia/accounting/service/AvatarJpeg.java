package fi.haagahelia.accounting.service;

import java.awt.image.BufferedImage;
import java.io.*;
import java.util.Base64;
import javax.imageio.*;
import javax.imageio.stream.*;

final class AvatarJpeg {
    private AvatarJpeg() {}

    // Decode just one small JPEG. Never persist embedded thumbnails, EXIF or trailing bytes.
    static byte[] normalize(String encoded) throws IOException {
        if (encoded == null || encoded.length() > 100000) throw new IOException();
        byte[] raw = Base64.getDecoder().decode(encoded);
        var reader = ImageIO.getImageReadersByFormatName("JPEG").next();
        BufferedImage image;
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(raw))) {
            reader.setInput(input, true, true);
            if (reader.getWidth(0) != 320 || reader.getHeight(0) != 320) throw new IOException();
            image = reader.read(0);
        } finally {
            reader.dispose();
        }
        var rgb = new BufferedImage(320, 320, BufferedImage.TYPE_INT_RGB);
        var graphics = rgb.createGraphics();
        try { graphics.drawImage(image, 0, 0, null); }
        finally { graphics.dispose(); }
        for (float quality : new float[]{0.9f, 0.8f, 0.65f, 0.45f}) {
            var bytes = new ByteArrayOutputStream();
            var writer = ImageIO.getImageWritersByFormatName("JPEG").next();
            try (var output = new MemoryCacheImageOutputStream(bytes)) {
                writer.setOutput(output);
                var params = writer.getDefaultWriteParam();
                params.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                params.setCompressionQuality(quality);
                writer.write(null, new IIOImage(rgb, null, null), params);
            } finally { writer.dispose(); }
            if (bytes.size() <= 75000) return bytes.toByteArray();
        }
        throw new IOException();
    }
}
