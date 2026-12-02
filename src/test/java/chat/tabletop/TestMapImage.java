package chat.tabletop;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import javax.imageio.ImageIO;
import org.springframework.web.multipart.MultipartFile;

record TestMapImage(String filename, String contentType, byte[] bytes) implements MultipartFile {
    static TestMapImage png(int width, int height) {
        var output = new ByteArrayOutputStream();
        try {
            ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB), "png", output);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return new TestMapImage("map.png", "image/png", output.toByteArray());
    }

    public String getName() { return "file"; }
    public String getOriginalFilename() { return filename; }
    public String getContentType() { return contentType; }
    public boolean isEmpty() { return bytes.length == 0; }
    public long getSize() { return bytes.length; }
    public byte[] getBytes() { return bytes; }
    public InputStream getInputStream() { return new ByteArrayInputStream(bytes); }
    public void transferTo(File file) throws IOException { Files.write(file.toPath(), bytes); }
}
