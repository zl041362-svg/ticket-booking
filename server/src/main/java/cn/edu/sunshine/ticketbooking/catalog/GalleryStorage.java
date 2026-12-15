package cn.edu.sunshine.ticketbooking.catalog;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.Locale;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

@Component
class GalleryStorage {
    private final Path root;

    GalleryStorage(@Value("${ticketing.media.root}") String root) {
        this.root = Path.of(root).toAbsolutePath().normalize();
    }

    record Picture(byte[] original, byte[] thumb, String mime, int width, int height) {}

    Picture prepare(MultipartFile file) {
        if (file == null || file.isEmpty()) throw TicketingException.invalid("请选择图片");
        if (file.getSize() > 5 * 1024 * 1024)
            throw new TicketingException(HttpStatus.PAYLOAD_TOO_LARGE, "IMAGE_TOO_LARGE", "图片不能超过 5 MB");
        try {
            byte[] bytes = file.getBytes();
            try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
                var readers = ImageIO.getImageReaders(input);
                if (!readers.hasNext()) throw TicketingException.invalid("图片内容无法识别");
                var reader = readers.next();
                try {
                    String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                    if (!format.matches("jpeg|png|webp")) throw TicketingException.invalid("仅支持 JPEG、PNG、WebP");
                    reader.setInput(input, true, true);
                    int w = reader.getWidth(0), h = reader.getHeight(0);
                    if (w < 1 || h < 1 || Math.max(w, h) > 8192 || (long) w * h > 16_000_000)
                        throw TicketingException.invalid("图片边长不能超过 8192 像素，总像素不能超过 1600 万");
                    reader.addIIOReadWarningListener((source, warning) -> {
                        throw TicketingException.invalid("图片解码异常");
                    });
                    return new Picture(bytes, thumbnail(reader.read(0)), "image/" + format, w, h);
                } finally {
                    reader.dispose();
                }
            }
        } catch (TicketingException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw TicketingException.invalid("图片损坏或格式不支持");
        }
    }

    private byte[] thumbnail(BufferedImage image) throws IOException {
        double scale = Math.min(1, 480.0 / Math.max(image.getWidth(), image.getHeight()));
        int w = Math.max(1, (int) Math.round(image.getWidth() * scale));
        int h = Math.max(1, (int) Math.round(image.getHeight() * scale));
        var thumb = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        var graphics = thumb.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.drawImage(image, 0, 0, w, h, null);
        } finally {
            graphics.dispose();
        }
        var bytes = new ByteArrayOutputStream();
        try (var output = new MemoryCacheImageOutputStream(bytes)) {
            ImageIO.write(thumb, "png", output);
        }
        return bytes.toByteArray();
    }

    private Path path(String key) {
        if (!key.matches("(original|thumb)/[a-f0-9-]{36}")) throw TicketingException.notFound("图片不存在");
        return root.resolve(key);
    }

    void write(String key, byte[] bytes) throws IOException {
        var file = path(key);
        Files.createDirectories(file.getParent());
        Files.write(file, bytes, StandardOpenOption.CREATE_NEW);
    }

    byte[] read(String key) {
        try {
            return Files.readAllBytes(path(key));
        } catch (IOException e) {
            throw TicketingException.notFound("图片暂不可用");
        }
    }
}
