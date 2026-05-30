# 语音日历工具 — Voice Calendar

基于语音交互的智能日历管理工具。用户通过语音说出日程安排，系统自动解析并添加到日历，支持查看、删除和到时提醒。

---

## 一、项目演进：从 Calendar-master 到 Voice Calendar

### 原始项目：`Calendar-master`

原项目为 JavaFX 桌面应用，架构如下：

```
Calendar-master/
├── JavaFX UI (MainViewController, EventController, VoiceController)
├── NLP 规则引擎 (NLPProcessorImpl, Natty 时间解析)
├── SQLite 持久化 (SqliteEventDAO)
├── 阿里云 ASR/TTS (AliyunASRClient, AliyunTTSClient, VoiceServiceImpl)
└── 提醒服务 (ReminderServiceImpl)
```

**痛点**：
- JavaFX 桌面端，无法跨设备使用
- 阿里云 ASR 需付费 API Key，门槛高
- 硬编码触发词/停用词，维护困难
- 无 LLM 智能解析，复杂自然语言识别率低
- 事件结束时间必填，不灵活

### 新项目：`voice-input-backend` + `voice-input-app`

| 维度 | 旧 (Calendar-master) | 新 (Voice Calendar) |
|------|---------------------|---------------------|
| **框架** | JavaFX 桌面应用 | Spring Boot REST + React SPA |
| **语音识别** | 阿里云 ASR（付费） | 浏览器 Web Speech API（免费） |
| **NLP 引擎** | 硬编码触发词规则 | **LLM 优先**（Ollama Qwen2.5）+ 规则降级 |
| **触发词管理** | 代码硬编码 | **SQLite 数据库表**，支持运行时增删 |
| **时长处理** | 固定 1 小时结束 | 智能识别，未说明时长则 endTime=null |
| **UI** | JavaFX 原生窗口 | React 响应式 Web 界面 |
| **提醒** | 桌面弹窗 | 浏览器通知 + 蜂鸣声 + Toast 弹窗 |
| **日历视图** | 基础列表 | 月历网格 + Hover 浮窗 + 事件面板 |

---

## 二、项目结构

```
voice-input-backend/               # Spring Boot 后端 (port 3002)
├── pom.xml
└── src/main/
    ├── java/com/example/voiceinput/
    │   ├── VoiceInputApplication.java        # 启动类
    │   ├── config/WebConfig.java             # CORS
    │   ├── model/
    │   │   ├── CalendarEvent.java            # 事件模型（endTime 可空）
    │   │   ├── IntentType.java               # ADD/DELETE/QUERY/MODIFY/UNKNOWN
    │   │   ├── ParsedResult.java             # NLP 解析结果
    │   │   └── VoiceRequest.java             # 语音请求 DTO
    │   ├── dao/
    │   │   ├── EventDAO.java                 # 事件 DAO 接口
    │   │   ├── SqliteEventDAO.java           # SQLite 实现（NULL endTime 兼容）
    │   │   └── NlpConfigDAO.java             # NLP 配置词表管理
    │   ├── service/
    │   │   ├── CalendarService.java          # 日历业务接口
    │   │   ├── NLPProcessor.java             # NLP 接口
    │   │   └── impl/
    │   │       ├── CalendarServiceImpl.java  # CRUD + 冲突检测
    │   │       ├── NLPProcessorImpl.java     # 规则引擎（DB 加载词表）
    │   │       └── LLMNLPProcessor.java      # LLM 引擎（Ollama Qwen2.5）
    │   └── controller/
    │       ├── CalendarController.java        # 核心 REST API
    │       └── NlpConfigController.java       # 配置词管理 API
    └── resources/application.yml             # 端口 & LLM 配置

voice-input-app/                    # React 前端 (port 5173)
├── index.html / package.json / vite.config.ts
└── src/
    ├── App.tsx / App.module.css              # 根布局
    ├── main.tsx                              # 入口
    ├── vite-env.d.ts
    ├── types/index.ts                        # TS 类型
    ├── constants/index.ts                    # 中文错误信息
    ├── utils/                                # storage / export / formatters
    ├── contexts/
    │   ├── HistoryContext.tsx                 # 历史记录共享状态
    │   └── CalendarContext.tsx                # 日历事件共享状态
    ├── hooks/
    │   ├── useSpeechRecognition.ts            # Web Speech API 状态机
    │   ├── useAudioVisualizer.ts              # 麦克风频率可视化
    │   ├── useHistory.ts                      # 历史 CRUD + localStorage
    │   ├── useCalendar.ts                     # 后端 API 调用
    │   └── useClipboard.ts                    # 剪贴板
    └── components/
        ├── VoiceRecorder/                     # 语音录制区
        ├── RecordButton/                      # 麦克风按钮（脉冲动画）
        ├── AudioVisualizer/                   # Canvas 频率柱状图
        ├── TranscriptionDisplay/              # 实时文字显示
        ├── CalendarView/                      # 月历视图
        ├── HistoryPanel/                      # 历史记录面板
        ├── HistoryToolbar/                    # 历史工具栏
        ├── HistoryItem/                       # 单条历史
        ├── ReminderAlert/                     # 提醒弹窗
        ├── EmptyState/                        # 空状态
        └── ErrorDisplay/                      # 错误横幅
```

---

## 三、后端 API

### 日历操作

| 方法 | 路径 | 说明 |
|------|------|------|
| `POST` | `/api/calendar/voice` | 语音文本 → NLP → 执行日历操作 |
| `GET` | `/api/calendar/events` | 获取所有事件 |
| `GET` | `/api/calendar/events/range?start=&end=` | 按日期范围查询 |
| `DELETE` | `/api/calendar/events/{id}` | 删除指定事件 |

### 提醒系统

| 方法 | 路径 | 说明 |
|------|------|------|
| `GET` | `/api/calendar/reminders/pending` | 获取 5 分钟内待提醒事件 |
| `POST` | `/api/calendar/reminders/{id}/ack` | 确认提醒已处理 |

### NLP 配置词管理

| 方法 | 路径 | 说明 |
|------|------|------|
| `GET` | `/api/nlp/words` | 查看所有配置词 |
| `POST` | `/api/nlp/words` | 新增配置词 `{word, category, intent}` |
| `DELETE` | `/api/nlp/words/{id}` | 删除配置词 |

### 语音请求格式

```json
POST /api/calendar/voice
{ "text": "明天下午三点半开会" }
```

### 语音响应格式

```json
{
  "success": true,
  "recognizedText": "明天下午三点半开会",
  "intent": "ADD",
  "confidence": 0.95,
  "engine": "rule",
  "message": "已添加「开会」2026-05-31 15:30",
  "events": [...],
  "candidates": [...]  // DELETE 多候选时返回
}
```

---

## 四、NLP 双引擎架构

```
用户语音 → Web Speech API → 文本
    ↓
POST /api/calendar/voice
    ↓
┌─ LLMNLPProcessor (Ollama Qwen2.5 7B) ─┐
│  超时 5s / 失败 → 降级                │
└────────────────────────────────────────┘
    ↓ fallback
┌─ NLPProcessorImpl (规则引擎) ──────────┐
│  从 nlp_config 表加载词表              │
│  意图分类 + Natty 时间解析 + 标题提取   │
└────────────────────────────────────────┘
    ↓
executeIntent() → 操作 SQLite → 返回结果
```

### LLM 模式（需 Ollama）

```bash
ollama pull qwen2.5:7b
ollama serve
```

### 规则引擎模式（默认降级，无需额外依赖）

LLM 不可用时自动降级，SQLite 词表支持运行时增删。

---

## 五、语音交互示例

| 说出 | 意图 | 结果 |
|------|------|------|
| `明天下午三点半开会` | ADD | 日历显示 15:30「开会」 |
| `预定后天上午十点到十二点的产品评审` | ADD | 15:30-17:30「会议」 |
| `明天下午三点到五点的会议` | ADD | 15:00-17:00「会议」 |
| `周五有什么安排` | QUERY | 列出周五所有事件 |
| `删除明天的会议` | DELETE | 删除匹配事件 |
| `明天下午的会议取消了` | DELETE | 搜索并删除 |
| `查看所有事件` | QUERY | 列出全部事件 |

---

## 六、时长处理规则

| 用户表述 | startTime | endTime | 日历显示 |
|---------|-----------|---------|---------|
| `明天下午三点开会` | 15:00 | null | `15:00 开会` |
| `明天三点到五点` | 15:00 | 17:00 | `15:00 - 17:00` |
| `明天下午三点两小时的会` | 15:00 | 17:00 | `15:00 - 17:00` |
| `明天下午三点半开始` | 15:30 | null | `15:30 开始` |

---

## 七、提醒机制

- 每个事件默认提前 **15 分钟** 设置提醒时间
- 前端每 **30 秒** 轮询 `GET /api/calendar/reminders/pending`
- 提醒触发时：
  1. **三段蜂鸣声**（Web Audio API，无需音频文件）
  2. **浏览器桌面通知**（需首次授权 `Notification` 权限）
  3. **右上角 Toast 弹窗**（事件标题 + 时间 + "知道了"按钮）
- 用户点击"知道了" → `POST /reminders/{id}/ack` → 标记已提醒

---

## 八、启动步骤

### 环境要求

- JDK 17+
- Node.js 18+
- Maven 3.8+
- Chrome / Edge 浏览器
- Ollama（可选，仅 LLM 模式需要）

### 1. 后端

```bash
cd voice-input-backend

# 首次运行或词表更新后删除旧数据库
rm -f calendar.db

# Maven 启动
mvn spring-boot:run
# → http://localhost:3002
```

IntelliJ IDEA：直接运行 `VoiceInputApplication.main()`

### 2. 前端

```bash
cd voice-input-app
npm install
npm run dev
# → http://localhost:5173
```

### 3. 可选：启动 LLM

```bash
ollama pull qwen2.5:7b  # 仅首次
ollama serve
```

---

## 九、从 Calendar-master 继承的代码

| 文件 | 继承程度 | 改动 |
|------|---------|------|
| `CalendarEvent.java` | 核心保留 | 新增 `@JsonInclude(NON_NULL)`，endTime 允许 null |
| `IntentType.java` | 完全保留 | 无改动 |
| `ParsedResult.java` | 完全保留 | 无改动 |
| `CalendarService.java` | 接口保留 | 无改动 |
| `CalendarServiceImpl.java` | 逻辑保留 | 冲突检测改为柔性（不阻止添加） |
| `NLPProcessor.java` | 接口保留 | 无改动 |
| `NLPProcessorImpl.java` | 重写 | DB 加载词表、时长解析、隐式意图、标题清理增强 |
| `EventDAO.java` | 接口保留 | 无改动 |
| `SqliteEventDAO.java` | 扩展 | NULL endTime 兼容、表结构变更 |

### 移除的代码

| 文件 | 原因 |
|------|------|
| JavaFX UI 层 (`MainViewController`, `EventController`, `VoiceController`) | 替换为 React SPA |
| 阿里云 SDK (`AliyunASRClient`, `AliyunTTSClient`) | 替换为浏览器 Web Speech API |
| `VoiceService` / `VoiceServiceImpl` / `MockVoiceService` | 语音交互移至前端 |
| `ReminderService` / `ReminderServiceImpl` / `ReminderListener` | 替换为轮询 + 浏览器通知 |
| `AppConfig.java` | 替换为 `application.yml` |

---

## 十、对比总结

| 特性 | Calendar-master（旧） | Voice Calendar（新） |
|------|----------------------|---------------------|
| 平台 | JavaFX 桌面端 | Web 应用（跨设备） |
| 前端技术 | JavaFX FXML | React 18 + TypeScript + Vite |
| 后端框架 | 无框架（main 方法启动） | Spring Boot 3.3 |
| 语音识别 | 阿里云 ASR（付费 API） | Chrome Web Speech API（免费） |
| NLP 引擎 | 硬编码规则 | LLM + 规则双引擎 |
| 配置词管理 | 代码写死 | SQLite 表 + REST API 动态管理 |
| 事件时长 | 固定 1 小时 | 智能识别，无时长仅显示开始时间 |
| 提醒方式 | JavaFX 弹窗 | 浏览器通知 + 蜂鸣 + Toast |
| 日历 UI | 列表视图 | 月历网格 + Hover 浮窗 |
| 部署 | JAR 包 | 前后端分离 |
