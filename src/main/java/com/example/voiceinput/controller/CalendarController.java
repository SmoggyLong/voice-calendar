package com.example.voiceinput.controller;

import com.example.voiceinput.model.*;
import com.example.voiceinput.service.CalendarService;
import com.example.voiceinput.service.impl.LLMNLPProcessor;
import com.example.voiceinput.service.impl.NLPProcessorImpl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/api/calendar")
public class CalendarController {

    private final CalendarService calendarService;
    private final LLMNLPProcessor llmProcessor;
    private final NLPProcessorImpl ruleProcessor;

    // 待提醒事件缓存：key=eventId, value=事件详情
    private final Map<String, CalendarEvent> pendingReminders = new ConcurrentHashMap<>();

    public CalendarController(CalendarService calendarService,
                              LLMNLPProcessor llmProcessor,
                              NLPProcessorImpl ruleProcessor) {
        this.calendarService = calendarService;
        this.llmProcessor = llmProcessor;
        this.ruleProcessor = ruleProcessor;
    }

    // ==================== 语音处理 ====================

    @PostMapping("/voice")
    public ResponseEntity<Map<String, Object>> processVoice(@RequestBody VoiceRequest request) {
        String text = request.getText();
        if (text == null || text.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "文本为空"));
        }

        ParsedResult result = llmProcessor.parse(text);
        String engine = "llm";

        if (!llmProcessor.isEnabled() || result.getIntent() == IntentType.UNKNOWN) {
            result = ruleProcessor.parse(text);
            engine = "rule";
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("recognizedText", text);
        resp.put("intent", result.getIntent().name());
        resp.put("confidence", result.getConfidence());
        resp.put("engine", engine);

        if (result.isAmbiguous()) {
            resp.put("message", result.getClarificationQuestion());
            return ResponseEntity.ok(resp);
        }

        String message = executeIntent(result, resp);
        resp.put("message", message);
        resp.put("events", calendarService.getAllEvents());

        System.out.println("[日历] \"" + text + "\" → " + engine + " → " + result.getIntent() + " → " + message);
        return ResponseEntity.ok(resp);
    }

    // ==================== 事件 CRUD ====================

    @GetMapping("/events")
    public ResponseEntity<List<CalendarEvent>> getAllEvents() {
        return ResponseEntity.ok(calendarService.getAllEvents());
    }

    @GetMapping("/events/range")
    public ResponseEntity<List<CalendarEvent>> getEventsByRange(
            @RequestParam String start, @RequestParam String end) {
        LocalDateTime st = LocalDateTime.parse(start, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        LocalDateTime ed = LocalDateTime.parse(end, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        return ResponseEntity.ok(calendarService.queryByTimeRange(st, ed));
    }

    @DeleteMapping("/events/{id}")
    public ResponseEntity<Map<String, Object>> deleteEvent(@PathVariable String id) {
        boolean deleted = calendarService.deleteEvent(id);
        return ResponseEntity.ok(Map.of(
            "success", deleted,
            "message", deleted ? "已删除" : "未找到该事件",
            "events", calendarService.getAllEvents()
        ));
    }

    // ==================== 提醒系统 ====================

    /** 获取当前待提醒的事件（前端轮询） */
    @GetMapping("/reminders/pending")
    public ResponseEntity<List<CalendarEvent>> getPendingReminders() {
        // 检查数据库中有哪些即将提醒的事件
        List<CalendarEvent> upcoming = calendarService.getUpcomingReminders(
            LocalDateTime.now(), 5);
        // 合并到 pendingReminders
        for (CalendarEvent e : upcoming) {
            pendingReminders.putIfAbsent(e.getId(), e);
        }
        return ResponseEntity.ok(new ArrayList<>(pendingReminders.values()));
    }

    /** 确认提醒已处理 */
    @PostMapping("/reminders/{id}/ack")
    public ResponseEntity<Map<String, Object>> ackReminder(@PathVariable String id) {
        pendingReminders.remove(id);
        calendarService.acknowledgeReminder(id);
        return ResponseEntity.ok(Map.of("success", true));
    }

    // ==================== 意图执行 ====================

    @SuppressWarnings("unchecked")
    private String executeIntent(ParsedResult result, Map<String, Object> resp) {
        switch (result.getIntent()) {
            case ADD:    return executeAdd(result);
            case DELETE: return executeDelete(result, resp);
            case QUERY:  return executeQuery(result);
            case MODIFY: return "修改功能请先删除原事件再添加新事件";
            default:     return "未能识别操作，试说「添加」「删除」「查看」";
        }
    }

    @SuppressWarnings("unchecked")
    private String executeAdd(ParsedResult result) {
        Object timeObj = result.getEntities().get("timeRange");
        if (timeObj == null) return "未识别到时间，例如「明天下午三点开会」";

        LocalDateTime[] timeRange = (LocalDateTime[]) timeObj;
        if (timeRange[0] == null) return "未识别到时间";

        String title = (String) result.getEntities().get("title");
        if (title == null || title.isEmpty()) title = "未命名事件";

        LocalDateTime endTime = timeRange.length > 1 ? timeRange[1] : null;
        CalendarEvent event = new CalendarEvent(title, timeRange[0], endTime);

        List<CalendarEvent> conflicts = calendarService.queryByTimeRange(
            timeRange[0], endTime != null ? endTime : timeRange[0].plusHours(1));
        if (!conflicts.isEmpty()) {
            calendarService.addEvent(event);
            String timeStr = timeRange[0].toLocalTime().toString().substring(0, 5);
            return String.format("已添加「%s」%s（⚠与「%s」冲突）", title, timeStr, conflicts.get(0).getTitle());
        }

        calendarService.addEvent(event);
        String dateStr = timeRange[0].toLocalDate().toString();
        String timeStr = timeRange[0].toLocalTime().toString().substring(0, 5);
        if (endTime != null) {
            return String.format("已添加「%s」%s %s-%s", title, dateStr, timeStr,
                endTime.toLocalTime().toString().substring(0, 5));
        }
        return String.format("已添加「%s」%s %s", title, dateStr, timeStr);
    }

    @SuppressWarnings("unchecked")
    private String executeDelete(ParsedResult result, Map<String, Object> resp) {
        Object timeObj = result.getEntities().get("timeRange");
        LocalDateTime[] timeRange = (LocalDateTime[]) timeObj;
        String keyword = (String) result.getEntities().get("title");

        List<CalendarEvent> candidates;

        // 搜索策略：优先时间+关键词，其次关键词，最后当天全部
        if (timeRange != null && keyword != null) {
            candidates = calendarService.queryByTimeAndTitle(timeRange[0], keyword);
        } else if (timeRange != null && timeRange[0] != null) {
            LocalDateTime end = timeRange.length > 1 && timeRange[1] != null
                ? timeRange[1] : timeRange[0].plusDays(1);
            candidates = calendarService.queryByTimeRange(timeRange[0], end);
        } else if (keyword != null) {
            candidates = calendarService.queryByKeyword(keyword);
        } else {
            // 什么都没识别到 → 返回当天所有事件供选择
            LocalDateTime today = LocalDateTime.now().toLocalDate().atStartOfDay();
            candidates = calendarService.queryByTimeRange(today, today.plusDays(1));
        }

        if (candidates.isEmpty()) {
            return keyword != null
                ? "未找到与「" + keyword + "」相关的事件"
                : "没有找到可删除的事件";
        }

        if (candidates.size() == 1) {
            CalendarEvent e = candidates.get(0);
            calendarService.deleteEvent(e.getId());
            return "已删除「" + e.getTitle() + "」";
        }

        // 多个匹配 → 列出候选项让用户选择
        List<Map<String, Object>> candidateList = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            CalendarEvent e = candidates.get(i);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("index", i + 1);
            item.put("id", e.getId());
            item.put("title", e.getTitle());
            item.put("date", e.getStartTime().toLocalDate().toString());
            item.put("time", e.getStartTime().toLocalTime().toString().substring(0, 5));
            candidateList.add(item);
        }
        resp.put("candidates", candidateList);

        StringBuilder sb = new StringBuilder("找到 " + candidates.size() + " 个匹配事件：");
        for (int i = 0; i < Math.min(candidates.size(), 5); i++) {
            CalendarEvent e = candidates.get(i);
            sb.append(String.format("「%d.%s」%s", i + 1, e.getTitle(),
                e.getStartTime().toLocalTime().toString().substring(0, 5)));
            if (i < Math.min(candidates.size(), 5) - 1) sb.append("，");
        }
        if (candidates.size() > 5) sb.append("等");
        sb.append("。请说「删除第X个」来指定");
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private String executeQuery(ParsedResult result) {
        Object timeObj = result.getEntities().get("timeRange");
        LocalDateTime[] timeRange = (LocalDateTime[]) timeObj;

        List<CalendarEvent> events;
        String scope;

        if (timeRange != null && timeRange[0] != null) {
            LocalDateTime end = timeRange.length > 1 && timeRange[1] != null
                ? timeRange[1] : timeRange[0].plusDays(1);
            events = calendarService.queryByTimeRange(timeRange[0], end);
            scope = timeRange[0].toLocalDate().toString();
        } else {
            events = calendarService.getAllEvents();
            scope = "全部";
        }

        if (events.isEmpty()) {
            return scope.equals("全部")
                ? "日历中暂无事件"
                : scope + " 暂无安排";
        }

        if (events.size() == 1) {
            CalendarEvent e = events.get(0);
            String time = e.getStartTime().toLocalTime().toString().substring(0, 5);
            String et = e.getEndTime() != null
                ? "-" + e.getEndTime().toLocalTime().toString().substring(0, 5) : "";
            return String.format("%s：%s%s「%s」", scope, time, et, e.getTitle());
        }

        StringBuilder sb = new StringBuilder(scope + "共 " + events.size() + " 个事件：");
        for (int i = 0; i < Math.min(events.size(), 5); i++) {
            CalendarEvent e = events.get(i);
            String time = e.getStartTime().toLocalTime().toString().substring(0, 5);
            sb.append(String.format("「%s」%s", e.getTitle(), time));
            if (i < Math.min(events.size(), 5) - 1) sb.append("、");
        }
        if (events.size() > 5) sb.append("等");
        return sb.toString();
    }
}
