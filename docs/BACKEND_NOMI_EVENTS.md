# 后端协议需求：思考态事件 + 分句情绪/强度

> 面向：服务端（WebSocket / TTS / LLM 调度）同学
> 客户端现状：Android 端 `VoiceCallActivity` + `EyeView` 已按本文协议预留解析，后端加上字段即可生效；旧字段完全兼容，不影响现有客户端。
> 相关代码：
> - [VoiceCallActivity.java](../app/src/main/java/com/lhht/xiaozhi/activities/VoiceCallActivity.java)（在 `onMessage` 统一解析 `emotion`/`intensity`，新增 `type = "thinking"` 分支）
> - [EyeView.java](../app/src/main/java/com/lhht/xiaozhi/views/EyeView.java)（`setThinking(boolean)`、`setEmotionByName(name, intensity)`）

---

## 一、背景：为什么加这两个

目前“眼睛”只在最终回复里拿到一个情绪，整轮回复从头到尾一个表情；用户说完到 AI 开口之间，眼睛只能干等。真人对话里有两个很强的“活人感”信号：

1. **思考反馈**：用户刚说完、AI 正在组织答案时，先给一个“嗯……在想”的状态，而不是让对方猜是不是没听到。
2. **分句情绪 + 强度**：一段长回复里，前一句开心、后一句安慰，表情跟着语义走；轻微的开心和特别开心也应该有强弱区别。

这两项都由客户端负责表现，后端只需要在合适的时机下发结构化消息即可，不需要出图、不需要管动画细节。

---

## 二、需求 1：思考态事件 `thinking`

### 2.1 消息格式

新增一种 WebSocket 消息类型：

```json
{"type": "thinking", "active": true}
```

结束思考态：

```json
{"type": "thinking", "active": false}
```

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `type` | string | 是 | 固定 `"thinking"` |
| `active` | boolean | 是 | `true` 进入思考态；`false` 结束思考态 |
| `stage` | string | 否 | 可选调试/扩展字段，如 `"understanding"` / `"generating"` / `"tool"`；客户端当前忽略 |
| `turn_id` | string/number | 否 | 可选轮次标识（服务端当前取本轮 `sentence_id`），用于服务端丢弃旧轮次迟到的 `false`；客户端当前忽略该字段 |

### 2.2 发送时机（重要）

推荐完整时序：

```
用户说完（VAD/ASR 判定结束）
        │
        ▼
服务端发  {"type":"thinking","active":true}
        │
   （LLM 思考 / 调工具 / 生成首句）
        │
        ├─ 正常：TTS 第一段音频开始下发前
        │        发 {"type":"thinking","active":false}
        ├─ 失败/取消/被打断：也要发 active:false
        └─ 超时：也要发 active:false
```

要求：

- **`active:true`**：在判定用户这句话说完、开始请求 LLM 之后立即发送；不要等 LLM 返回。
- **`active:false`**：在以下任意时刻发送，晚一点客户端会自动兜底，但建议显式关闭：
  - TTS 首段音频 / `tts state=start` 之前或同时；
  - LLM 请求失败、超时、被取消；
  - 用户开口打断、连接断开前（断开后客户端页面也会停，不强制）；
  - 如果这一轮不需要思考（例如直接命中缓存/固定回复），可以不发 `thinking`，不影响。
- **一次 `true` 必须配一次 `false`**，避免后端异常时一直停在思考态。客户端已有兜底：收到新的 `emotion` 或检测到 AI 开始出声会自动退出思考态。

### 2.3 客户端表现

- `active:true`：眼睛变成“一只眼眯起来上瞟”的思考表情，右上角三个小点依次亮起；暂停待机随机小动作，不会和扫视/偷笑打架。
- `active:false`：平滑恢复当前情绪（通常是中性待机）。
- 兼容性：旧版客户端不认识 `thinking` 类型，会走现有 `default` 分支只打日志，不影响主流程；所以后端可以先发，客户端逐步升级。

---

## 三、需求 2：分句情绪 `emotion` + 强度 `intensity`

### 3.1 消息格式

客户端已经在 `onMessage` 里统一读取任意消息上的 `emotion` 字段；现在增加可选的 `intensity`：

```json
{
  "type": "tts",
  "state": "sentence_start",
  "text": "太好啦，今天辛苦你啦！",
  "emotion": "laughing",
  "intensity": 0.9
}
```

也兼容挂在 `llm` 等任意消息上（按现有逻辑，任意消息带 `emotion` 都会更新）：

```json
{
  "type": "llm",
  "text": "...",
  "emotion": "happy",
  "intensity": 0.6
}
```

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `emotion` | string | 否 | 21 个枚举值之一（见下表），大小写不敏感；未知值客户端会安全回落到中性并打日志 |
| `intensity` | number | 否 | 情绪强度，范围 `0.0 ~ 1.0`，缺省按 `1.0`；越界客户端会夹紧；`emotion` 为 `neutral` 时忽略 |

`intensity` 的含义：

- `0.0`：几乎贴近待机形态（略有情绪倾向）
- `0.5`：半强度，适合日常轻快、轻微关心
- `1.0`：完整表情（默认）
- 情绪小装饰（爱心、泪滴、问号、闪光等）的透明度也会随强度缩放，低强度不会突然冒出很夸张的道具。

### 3.2 `emotion` 枚举（21 个，必须保持同名）

```
neutral, happy, laughing, funny, loving, kissy, confident, cool,
winking, silly, sad, angry, crying, surprised, shocked,
embarrassed, thinking, confused, relaxed, sleepy, delicious
```

> 注意：客户端枚举名与服务端取值刻意同名（`valueOf` 直转），新增或改名需要两边同步。

### 3.3 发送建议

1. **按句下发**：在每条 `tts` 的 `sentence_start` 上带这一句的 `emotion` + `intensity`，表情会跟着这一句开始变化。长回复不要只在整轮开头给一个情绪。
2. **同一情绪延续可省略**：某句和上一句情绪相同/相近时，可以不传 `emotion`（客户端保持上一个表情），避免每句都闪一下。
3. **需要回归中性时显式传 `"emotion": "neutral"`**：不传不等于回到中性，而是保持上一个表情，直到 `tts state=stop` 客户端复位。
4. **`tts` 的 `stop/end` 不需要带情绪**：客户端收到 `stop` 会自己回到待机中性。
5. **优先级**：消息里同时有 `emotion` 和正文 emoji 时，以 `emotion` 字段为准；没有 `emotion` 时才用正文里的 emoji 兜底（emoji 路径 `intensity` 固定按 1.0）。
6. **别发空字符串情绪**：`"emotion": ""` 会被客户端视为“没有情绪”，不会触发变化；这是为了兼容现有协议，不是报错。

### 3.4 长回复示例

```json
{"type":"thinking","active":true}
{"type":"llm","text":"好啦好啦，我陪你聊聊～"}
{"type":"thinking","active":false}
{"type":"tts","state":"start"}
{"type":"tts","state":"sentence_start","text":"太好啦，今天辛苦你啦！","emotion":"laughing","intensity":0.9}
{"type":"tts","state":"sentence_start","text":"不过你要记得早点休息。","emotion":"loving","intensity":0.55}
{"type":"tts","state":"sentence_start","text":"那我先不打扰你啦。","emotion":"relaxed","intensity":0.7}
{"type":"tts","state":"stop"}
```

客户端效果：

- 用户说完 → 思考眼 + 三个点；
- 第一句 → 笑眼 + 小闪光（强度 0.9）；
- 第二句 → 爱心眼（强度 0.55，眼型/爱心比满强度柔和）；
- 第三句 → 放松笑眼；
- `stop` → 回到待机椭圆眼，开始待机随机小动作。

---

## 四、兼容性与边界

| 场景 | 期望行为 |
|---|---|
| 后端暂未升级，不发 `thinking` | 客户端不进入思考态，其余功能不受影响 |
| 只发 `thinking:true`，忘了 `false` | 收到下一条 `emotion` 或 AI 开始说话，客户端会自动退出思考态；仍建议后端补齐 `false` |
| `tts sentence_start` 带 `emotion` 但无 `intensity` | 按 `intensity = 1.0` 处理 |
| `intensity` 超出 0~1 或为非法值 | 客户端夹紧；非法 JSON 数值按缺省处理，不应导致断连 |
| 未知 `emotion` 字符串 | 客户端回落为 `neutral`，打一条 warn 日志，不崩溃、不卡流程 |
| `emotion` 与正文 emoji 同时存在 | 以 `emotion` 字段为准 |
| `emotion` 为 `neutral` | 回到中性，忽略 `intensity` |
| 用户打断 / `stt` 消息到达 | 客户端会先复位情绪；随后如有新一轮思考再发 `thinking:true` |

---

## 五、联调验收清单

后端改完后，按下面顺序自测即可（客户端无需改动）：

1. **正常一轮**：`thinking true` → 思考眼 + 三个点；约 1 秒后 `thinking false` + TTS → 恢复并说第一句。
2. **没有思考**：直接 TTS，不出现思考眼，也不残留。
3. **LLM 超时/报错**：`thinking true` 后发 `thinking false`，眼睛回到待机，不能一直保持思考眼。
4. **长回复分句换情绪**：三句分别 `laughing(0.9)`、`loving(0.55)`、`relaxed(0.7)`，观察每句开始时眼型和装饰平滑切换。
5. **强度差异**：同一句分别用 `intensity:0.2` 和 `intensity:1.0` 发 `loving`，后者爱心更明显、眼型更弯。
6. **缺省兼容**：只发 `emotion` 不发 `intensity`，按 1.0 表现。
7. **非法值**：`emotion:"unknown_xxx"` 不崩；`intensity:"abc"` 或 2.0 不崩。
8. **打断**：AI 说话中用户再开口，眼睛复位；新一轮 `thinking true` 正常进入思考态。

---

## 六、可选后续扩展（暂不要求）

如果后面希望继续丰富，可以按同样方式加：

- `action` / `intent` 字段：例如 `nod`、`look_around`、`sleep`、`wake`、`cheer`，客户端直接播放对应动作，不局限于 21 个情绪。
- 主动互动事件：服务端主动推送问候/提醒/节日彩蛋时，带上 `emotion` + `action` 即可驱动眼睛，客户端可以再加打扰频率限制。
- 说话过程中的重点词时间戳：用于让装饰同步重音（当前不需要）。
