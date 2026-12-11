package com.archiver.console.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CaptchaControllerTest {

    @SuppressWarnings("unchecked")
    private String answerOf(CaptchaController controller, String token) throws Exception {
        Field entriesField = CaptchaController.class.getDeclaredField("entries");
        entriesField.setAccessible(true);
        ConcurrentHashMap<String, Object> entries =
                (ConcurrentHashMap<String, Object>) entriesField.get(controller);
        Object entry = entries.get(token);
        assertNotNull(entry, "验证码条目应存在");
        Field textField = entry.getClass().getDeclaredField("text");
        textField.setAccessible(true);
        return (String) textField.get(entry);
    }

    @Test
    @DisplayName("验证码签发后可用一次，且答案校验大小写不敏感")
    void issueAndVerifyOnce() throws Exception {
        CaptchaController controller = new CaptchaController();

        Map<String, Object> issued = controller.issue();
        assertTrue((Boolean) issued.get("success"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) issued.get("data");
        String token = (String) data.get("token");
        String image = (String) data.get("image");
        assertNotNull(token);
        assertTrue(image.startsWith("data:image/png;base64,"));

        String answer = answerOf(controller, token);
        assertEquals(4, answer.length());

        assertTrue((Boolean) controller.verify(
                new CaptchaController.VerifyRequest(token, answer.toLowerCase())).get("success"));

        // 一次性消费：同一 token 再次校验必须失败
        assertFalse((Boolean) controller.verify(
                new CaptchaController.VerifyRequest(token, answer)).get("success"));
    }

    @Test
    @DisplayName("验证码答案错误时校验失败")
    void wrongAnswerFails() throws Exception {
        CaptchaController controller = new CaptchaController();
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) controller.issue().get("data");
        String token = (String) data.get("token");
        String wrong = "A".equals(answerOf(controller, token)) ? "B" : "A";
        assertFalse((Boolean) controller.verify(
                new CaptchaController.VerifyRequest(token, wrong)).get("success"));
    }
}
