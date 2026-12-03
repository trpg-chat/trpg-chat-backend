package chat.tabletop;

import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import org.springframework.http.MediaType;
import org.springframework.web.multipart.MultipartFile;

record ServerIcon(String contentType, byte[] contents) {
    private static final int MAX_EDGE = 256;

    static ServerIcon compress(MultipartFile file) {
        if (file.isEmpty() || file.getSize() > 8 * 1024 * 1024) {
            throw ApiException.invalid("图标文件大小须在 1 字节至 8 MiB 之间");
        }
        try (var stream = file.getInputStream(); var input = new MemoryCacheImageInputStream(stream)) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw ApiException.invalid("图标须为有效的 PNG 或 JPEG 图片");
            var reader = readers.next();
            try {
                var format = reader.getFormatName();
                if (!"png".equalsIgnoreCase(format) && !"jpeg".equalsIgnoreCase(format)) {
                    throw ApiException.invalid("图标须为 PNG 或 JPEG 图片");
                }
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (Math.max(width, height) > 12000 || (long) width * height > 24000000L) {
                    throw ApiException.invalid("图标不能超过 2400 万像素，每边最长 12000 像素");
                }
                var params = reader.getDefaultReadParam();
                int sample = Math.max(1, Math.max(width, height) / (MAX_EDGE * 4));
                params.setSourceSubsampling(sample, sample, 0, 0);
                var source = reader.read(0, params);
                double scale = Math.min(1.0, (double) MAX_EDGE / Math.max(width, height));
                boolean alpha = source.getColorModel().hasAlpha();
                var image = new BufferedImage(Math.max(1, (int) Math.round(width * scale)),
                        Math.max(1, (int) Math.round(height * scale)),
                        alpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
                var graphics = image.createGraphics();
                try {
                    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                    graphics.drawImage(source, 0, 0, image.getWidth(), image.getHeight(), null);
                } finally {
                    graphics.dispose();
                }
                return encode(image, alpha);
            } finally {
                reader.dispose();
            }
        } catch (IOException error) {
            throw ApiException.invalid("无法读取或压缩图标图片");
        }
    }

    private static ServerIcon encode(BufferedImage image, boolean alpha) throws IOException {
        var writer = ImageIO.getImageWritersByFormatName(alpha ? "png" : "jpeg").next();
        var bytes = new ByteArrayOutputStream();
        try (var output = new MemoryCacheImageOutputStream(bytes)) {
            var params = writer.getDefaultWriteParam();
            if (!alpha) {
                params.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                params.setCompressionQuality(0.82f);
            }
            writer.setOutput(output);
            writer.write(null, new IIOImage(image, null, null), params);
        } finally {
            writer.dispose();
        }
        return new ServerIcon(alpha ? MediaType.IMAGE_PNG_VALUE : MediaType.IMAGE_JPEG_VALUE, bytes.toByteArray());
    }
}
