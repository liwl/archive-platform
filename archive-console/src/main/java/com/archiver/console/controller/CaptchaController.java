package com.archiver.console.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 登录验证码。
 *
 * <p>验证码一次性消费、限时有效（默认 120 秒）。图片由 Java2D 现场绘制，
 * 不依赖外部字体或第三方库。答案只存在服务端内存，不随响应下发。
 */
@RestController
@RequestMapping("/api/auth/captcha")
public class CaptchaController {

    private static final int TTL_SECONDS = 120;
    private static final int MAX_ENTRIES = 500;
    /** 去掉 0/O、1/I/l 等易混淆字符。 */
    private static final char[] CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    @GetMapping
    public Map<String, Object> issue() {
        cleanup();
        String text = randomText();
        String token = UUID.randomUUID().toString().replace("-", "");
        entries.put(token, new Entry(text, Instant.now().plusSeconds(TTL_SECONDS)));
        return ArchiveApiController.ok(Map.of(
                "token", token,
                "image", "data:image/png;base64," + Base64.getEncoder().encodeToString(render(text))));
    }

    @PostMapping("/verify")
    public Map<String, Object> verify(@RequestBody VerifyRequest req) {
        if (req == null || req.token() == null || req.answer() == null) {
            return ArchiveApiController.fail("CAPTCHA_INVALID", "验证码参数不完整");
        }
        // remove 保证一次性：同一 token 复查必然失败
        Entry entry = entries.remove(req.token());
        if (entry == null || entry.expiresAt().isBefore(Instant.now())) {
            return ArchiveApiController.fail("CAPTCHA_EXPIRED", "验证码错误或已过期");
        }
        if (!entry.text().equalsIgnoreCase(req.answer().trim())) {
            return ArchiveApiController.fail("CAPTCHA_WRONG", "验证码错误");
        }
        return ArchiveApiController.ok(true);
    }

    private String randomText() {
        StringBuilder sb = new StringBuilder(4);
        for (int i = 0; i < 4; i++) sb.append(CHARS[random.nextInt(CHARS.length)]);
        return sb.toString();
    }

    private void cleanup() {
        Instant now = Instant.now();
        entries.entrySet().removeIf(e -> e.getValue().expiresAt().isBefore(now));
        if (entries.size() >= MAX_ENTRIES) {
            entries.keySet().stream()
                    .limit(entries.size() - MAX_ENTRIES + 1L)
                    .forEach(entries::remove);
        }
    }

    private byte[] render(String text) {
        int width = 132;
        int height = 44;
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(new Color(244, 247, 251));
            g.fillRect(0, 0, width, height);
            // 干扰线
            for (int i = 0; i < 5; i++) {
                g.setColor(new Color(150 + random.nextInt(80), 150 + random.nextInt(80), 150 + random.nextInt(80)));
                g.drawLine(random.nextInt(width), random.nextInt(height),
                        random.nextInt(width), random.nextInt(height));
            }
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 26));
            FontMetrics fm = g.getFontMetrics();
            int x = (width - fm.stringWidth(text)) / 2;
            for (char c : text.toCharArray()) {
                g.setColor(new Color(20 + random.nextInt(70), 50 + random.nextInt(70), 90 + random.nextInt(80)));
                g.drawString(String.valueOf(c), x, 30 + random.nextInt(7) - 3);
                x += fm.charWidth(c) + 2;
            }
            // 噪点
            for (int i = 0; i < 30; i++) {
                g.setColor(new Color(random.nextInt(256), random.nextInt(256), random.nextInt(256)));
                g.fillRect(random.nextInt(width), random.nextInt(height), 1, 1);
            }
        } finally {
            g.dispose();
        }
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(img, "png", out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("生成验证码图片失败", e);
        }
    }

    private record Entry(String text, Instant expiresAt) {}

    /** 验证码校验请求。 */
    public record VerifyRequest(String token, String answer) {}
}
