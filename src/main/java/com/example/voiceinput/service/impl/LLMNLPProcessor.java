package com.example.voiceinput.service.impl;

import com.example.voiceinput.model.CalendarEvent;
import com.example.voiceinput.model.IntentType;
import com.example.voiceinput.model.ParsedResult;
import com.example.voiceinput.service.NLPProcessor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Component
public class LLMNLPProcessor implements NLPProcessor {

    private final boolean enabled;
    private final String ollamaUrl;
    private final String model;
    private final int timeoutMs;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient httpClient;

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    public LLMNLPProcessor(
            @Value("${nlp.llm.enabled:true}") boolean enabled,
            @Value("${nlp.llm.url:http://localhost:11434/api/generate}") String ollamaUrl,
            @Value("${nlp.llm.model:qwen2.5:7b}") String model,
            @Value("${nlp.llm.timeout:3000}") int timeoutMs) {
        this.enabled = enabled;
        this.ollamaUrl = ollamaUrl;
        this.model = model;
        this.timeoutMs = timeoutMs;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    public boolean isEnabled() { return enabled; }

    @Override
    public ParsedResult parse(String text) {
        if (!enabled) return new ParsedResult(IntentType.UNKNOWN, Collections.emptyMap(), 0.0);

        try {
            String prompt = buildPrompt(text);
            String response = callOllama(prompt);
            if (response == null) return new ParsedResult(IntentType.UNKNOWN, Collections.emptyMap(), 0.0);

            return parseLLMResponse(response);
        } catch (Exception e) {
            System.out.println("[NLP-LLM] 调用失败，降级: " + e.getMessage());
            return new ParsedResult(IntentType.UNKNOWN, Collections.emptyMap(), 0.0);
        }
    }

    @Override
    public ParsedResult parseConfirmation(String text, List<CalendarEvent> candidates) {
        return new ParsedResult(IntentType.UNKNOWN, Collections.emptyMap(), 0.0);
    }

    private String buildPrompt(String text) {
        return """
你是一个日历助手。从用户输入中提取日程信息，返回纯JSON。

{
  "intent": "ADD|DELETE|QUERY|MODIFY|UNKNOWN",
  "title": "事件标题，无标题填null",
  "startTime": "yyyy-MM-dd HH:mm 格式，无时间填null",
  "endTime": "yyyy-MM-dd HH:mm 格式，未指定结束时间或时长则填null",
  "confidence": 0.0到1.0的置信度
}

规则：
1. 用户指定了结束时间（如"到五点"）或时长（如"两小时"）→ 计算 endTime
2. 用户只说了一个开始时间 → endTime 为 null
3. "明天""后天""周X"等 → 转为具体日期（当前日期为参考）
4. "下午/晚上X点" → 转为24小时制
5. 仅提取事件本身，忽略语气词和标点

示例：
- "明天下午三点半开会" → {"intent":"ADD","title":"开会","startTime":"明天日期 15:30","endTime":null,"confidence":0.95}
- "明天下午三点到五点的会议" → {"intent":"ADD","title":"会议","startTime":"明天日期 15:00","endTime":"明天日期 17:00","confidence":0.95}
- "周五有什么安排" → {"intent":"QUERY","title":null,"startTime":"本周五日期","endTime":null,"confidence":0.9}
- "删除明天的会议" → {"intent":"DELETE","title":"会议","startTime":"明天日期","endTime":null,"confidence":0.9}

输入：""" + text;
    }

    private String callOllama(String prompt) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            body.put("prompt", prompt);
            body.put("stream", false);
            body.put("options", Map.of("temperature", 0.1, "num_predict", 256));

            String json = mapper.writeValueAsString(body);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(ollamaUrl))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofMillis(timeoutMs))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode root = mapper.readTree(response.body());
            String content = root.path("response").asText();
            System.out.println("[NLP-LLM] 原始响应: " + content);
            return content;
        } catch (Exception e) {
            System.out.println("[NLP-LLM] 调用异常: " + e.getMessage());
            return null;
        }
    }

    private ParsedResult parseLLMResponse(String response) {
        try {
            // 提取 JSON 部分（去掉可能的 markdown 包裹）
            String json = response.trim();
            int start = json.indexOf('{');
            int end = json.lastIndexOf('}');
            if (start >= 0 && end > start) {
                json = json.substring(start, end + 1);
            }

            JsonNode root = mapper.readTree(json);

            IntentType intent = IntentType.UNKNOWN;
            try {
                intent = IntentType.valueOf(root.path("intent").asText("UNKNOWN").toUpperCase());
            } catch (IllegalArgumentException ignored) {}

            double confidence = root.path("confidence").asDouble(0.7);
            String title = root.path("title").asText();
            if (title == null || title.isBlank() || "null".equals(title)) title = null;

            Map<String, Object> entities = new HashMap<>();

            String startTimeStr = root.path("startTime").asText();
            if (startTimeStr != null && !startTimeStr.isBlank() && !"null".equals(startTimeStr)) {
                try {
                    LocalDateTime startTime = LocalDateTime.parse(startTimeStr, FMT);
                    String endTimeStr = root.path("endTime").asText();
                    LocalDateTime endTime = null;
                    if (endTimeStr != null && !endTimeStr.isBlank() && !"null".equals(endTimeStr)) {
                        endTime = LocalDateTime.parse(endTimeStr, FMT);
                    }
                    entities.put("timeRange", new LocalDateTime[]{startTime, endTime});
                } catch (Exception e) {
                    System.out.println("[NLP-LLM] 时间解析失败: " + startTimeStr);
                }
            }

            if (title != null) entities.put("title", title.trim());

            System.out.println("[NLP-LLM] 解析结果: intent=" + intent + " title=" + title + " confidence=" + confidence);
            return new ParsedResult(intent, entities, confidence);

        } catch (Exception e) {
            System.out.println("[NLP-LLM] JSON解析失败: " + e.getMessage());
            return new ParsedResult(IntentType.UNKNOWN, Collections.emptyMap(), 0.0);
        }
    }
}
