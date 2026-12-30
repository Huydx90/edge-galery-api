# Hướng dẫn sử dụng API của EngKid Edge Gallery

App chạy một máy chủ HTTP ngay trên điện thoại. Các model xử lý trên máy, không gửi dữ liệu lên mạng. API theo chuẩn OpenAI nên dùng được với các thư viện OpenAI có sẵn.

| Việc cần làm | API | Model cần tải trong app |
| :--- | :--- | :--- |
| Kiểm tra server | `GET /health` | Không |
| Xem model đang dùng được | `GET /v1/models` | Không |
| Giọng nói → chữ | `POST /v1/audio/transcriptions` | Parakeet TDT 0.6B ASR |
| Chữ → giọng nói | `POST /v1/audio/speech` | Kokoro 82M (TTS) |
| Chat, hỏi về ảnh | `POST /v1/chat/completions` | Một model chat, ví dụ Gemma-4-E2B-it |
| Điều khiển app từ xa | `/api/v1/...` | Không |

Hai API âm thanh **không cần** model chat.

## 1. Chuẩn bị

1. Tải các model cần dùng trong app.
2. Mở **Local API Server** ở màn hình chính.
3. Nếu cần chat, chọn model ở mục **Downloaded Models**. Nếu chỉ dùng âm thanh thì không cần chọn.
4. Giữ cổng `8080`. Bật **Allow LAN access** nếu gọi từ thiết bị khác cùng Wi-Fi.
5. Bấm **Start Server**. Nếu Android hỏi quyền mạng nội bộ thì đồng ý.

Địa chỉ gọi API:

| Gọi từ đâu | Địa chỉ |
| :--- | :--- |
| App khác trên cùng điện thoại | `http://127.0.0.1:8080` |
| Thiết bị cùng Wi-Fi | `http://<IP điện thoại>:8080` (IP hiện trên màn hình server) |
| Máy tính nối cáp USB | Chạy `adb forward tcp:8080 tcp:8080`, rồi dùng `http://127.0.0.1:8080` |

Các ví dụ bên dưới dùng biến này:

```bash
BASE=http://192.168.1.42:8080
```

> **Bảo mật:** `/health` và các API `/v1/...` không cần mật khẩu. Khi bật Allow LAN access, mọi thiết bị cùng mạng đều gọi được. Chỉ bật trên mạng bạn tin tưởng.

Nếu thư viện bắt buộc có API key, điền chuỗi bất kỳ, ví dụ `local`.

## 2. Kiểm tra server: `GET /health`

```bash
curl $BASE/health
```

```json
{"status":"ok","server":"ai-edge-gallery","model_loaded":true,"model":"Gemma-4-E2B-it"}
```

`model_loaded` chỉ nói về model **chat**. Giá trị `false` không ảnh hưởng đến hai API âm thanh.

## 3. Danh sách model: `GET /v1/models`

```bash
curl $BASE/v1/models
```

```json
{
  "object": "list",
  "data": [
    {"id":"Gemma-4-E2B-it","object":"model","created":0,"owned_by":"local","type":"chat"},
    {"id":"Parakeet TDT 0.6B ASR","object":"model","created":0,"owned_by":"local","type":"asr","default":true},
    {"id":"Kokoro 82M (TTS)","object":"model","created":0,"owned_by":"local","type":"tts","default":true}
  ]
}
```

- `type`: `chat` là chat, `asr` là nghe thành chữ, `tts` là đọc chữ.
- `default: true`: model được dùng khi yêu cầu không ghi `model`.
- Model chat chỉ hiện khi đang được nạp. Model âm thanh hiện khi đã tải về.

Dùng đúng giá trị `id` này cho trường `model`.

## 4. Giọng nói → chữ: `POST /v1/audio/transcriptions`

```bash
curl $BASE/v1/audio/transcriptions \
  -F file=@speech.wav \
  -F model="Parakeet TDT 0.6B ASR"
```

```json
{"text":"There are lots of green trees, a small lake, and some people walking along the path."}
```

| Trường (form-data) | Bắt buộc | Ý nghĩa |
| :--- | :---: | :--- |
| `file` | Có | File WAV, PCM 16-bit, **16 kHz, mono**, tối đa 25 MB (khoảng 13 phút) |
| `model` | Không | Bỏ trống thì dùng model mặc định |
| `language` | Không | Mã 2 chữ, ví dụ `en`. Model tự nhận ngôn ngữ nên trường này chỉ dùng để kiểm tra; ngôn ngữ không hỗ trợ sẽ báo lỗi |
| `response_format` | Không | `json` (mặc định), `text`, hoặc `verbose_json` |
| `timestamp_granularities[]` | Không | Nhận `segment` hoặc `word`, nhưng không có thời gian theo từng từ |

`verbose_json` có thêm độ dài và từng đoạn, thời gian tính bằng giây:

```json
{
  "task": "transcribe",
  "duration": 5.2,
  "text": "...",
  "segments": [{"id":0,"start":0.0,"end":3.1,"text":"..."}]
}
```

File MP3, M4A hoặc WAV khác định dạng cần chuyển trước:

```bash
ffmpeg -i input.m4a -ar 16000 -ac 1 -c:a pcm_s16le speech.wav
```

Audio dài được tự cắt ở chỗ yên lặng thành các đoạn tối đa 4,4 giây. Bạn không cần tự cắt. File tải lên bị xoá khi yêu cầu kết thúc.

## 5. Chữ → giọng nói: `POST /v1/audio/speech`

```bash
curl $BASE/v1/audio/speech \
  -H "Content-Type: application/json" \
  -d '{"model":"Kokoro 82M (TTS)","input":"Hello, how are you?","voice":"af_heart","speed":0.9}' \
  -o hello.wav
```

Kết quả là **file âm thanh**, không phải JSON. Khi có lỗi thì kết quả là JSON, nên hãy kiểm tra mã HTTP trước khi phát.

| Trường (JSON) | Bắt buộc | Ý nghĩa |
| :--- | :---: | :--- |
| `input` | Có | Nội dung cần đọc, tối đa 4096 ký tự. Emoji và ký hiệu Markdown không được đọc |
| `model` | Không | Bỏ trống thì dùng model mặc định |
| `voice` | Không | Tên giọng, Kokoro mặc định `af_heart` |
| `response_format` | Không | `wav` (mặc định, 24 kHz, mono, 16-bit) hoặc `pcm` (như trên nhưng không có phần đầu file). Chưa có MP3 |
| `speed` | Không | `0.25` đến `4`, mặc định `1`. Đổi tốc độ, không đổi cao độ |

Một số giọng tiếng Anh của Kokoro:

| | Nữ | Nam |
| :--- | :--- | :--- |
| Mỹ | `af_heart`, `af_bella`, `af_nicole`, `af_sarah`, `af_sky` | `am_adam`, `am_echo`, `am_michael`, `am_puck` |
| Anh | `bf_alice`, `bf_emma`, `bf_isabella`, `bf_lily` | `bm_daniel`, `bm_fable`, `bm_george`, `bm_lewis` |

Muốn xem đủ các giọng, gửi một tên giọng sai; thông báo lỗi sẽ liệt kê tất cả. Kokoro không có giọng tiếng Việt.

Mẹo:

- Đọc từ đơn thì thêm dấu chấm: `"trees."` rõ hơn `"trees"`.
- Âm thanh chỉ được trả về khi đã đọc xong toàn bộ. Với văn bản dài, gửi từng câu để nghe sớm hơn.
- File trả về là 24 kHz. Muốn đưa vào API nghe thì đổi sang 16 kHz trước.

## 6. Chat: `POST /v1/chat/completions`

Cần nạp một model chat trong app trước. `model` phải trùng đúng `id` của model đang nạp.

```bash
curl $BASE/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{
    "model": "Gemma-4-E2B-it",
    "expose_thinking": false,
    "messages": [
      {"role": "system", "content": "You are a friendly English teacher."},
      {"role": "user", "content": "Correct my sentence: She go to school."}
    ]
  }'
```

Câu trả lời nằm ở `choices[0].message.content`.

| Trường | Bắt buộc | Ý nghĩa |
| :--- | :---: | :--- |
| `model` | Có | `id` của model chat đang nạp |
| `messages` | Có | Lịch sử hội thoại. Tin cuối cùng phải có `role` là `user` |
| `stream` | Không | `true` để nhận chữ dần dần. Mặc định `false` |
| `max_tokens` | Không | Giới hạn độ dài câu trả lời |
| `expose_thinking` | Không | Mặc định `true`. Đặt `false` để tắt phần suy nghĩ (`reasoning_content`) |

`temperature` và `top_p` được chấp nhận nhưng **không có tác dụng**. Hãy chỉnh trong app, mục **Model Configs**.

Server không nhớ hội thoại. Mỗi lần gọi phải gửi lại các tin nhắn cũ (`user` và `assistant`) trong `messages`.

**Nhận dần (`"stream": true`)**: mỗi phần là một dòng `data: {...}`, chữ mới nằm ở `choices[0].delta.content`, kết thúc bằng `data: [DONE]`. Lỗi giữa chừng cũng đến dưới dạng một dòng `data: {"error":{...}}`.

**Gửi ảnh**: model phải hỗ trợ ảnh (có nhãn **Vision**). Ảnh JPEG, PNG hoặc WebP, tối đa 8 MB, dạng base64 và chỉ đặt trong tin cuối cùng. Không nhận link ảnh trên mạng.

```json
{
  "model": "Gemma-4-E2B-it",
  "messages": [{
    "role": "user",
    "content": [
      {"type": "text", "text": "Describe this picture."},
      {"type": "image_url", "image_url": {"url": "data:image/jpeg;base64,..."}}
    ]
  }]
}
```

## 7. Ví dụ trong code

### Python

```python
from openai import OpenAI

client = OpenAI(base_url="http://192.168.1.42:8080/v1", api_key="local")

# Chữ -> giọng nói
speech = client.audio.speech.create(
    model="Kokoro 82M (TTS)", voice="af_heart",
    input="Hello, how are you?", response_format="wav",
)
speech.write_to_file("hello.wav")

# Giọng nói -> chữ
with open("speech.wav", "rb") as f:
    print(client.audio.transcriptions.create(model="Parakeet TDT 0.6B ASR", file=f).text)
```

### JavaScript

```javascript
const BASE = "http://192.168.1.42:8080";

async function check(res) {
  if (!res.ok) throw new Error((await res.json()).error.message);
  return res;
}

// Chữ -> giọng nói, rồi phát luôn
async function speak(text) {
  const res = await check(await fetch(`${BASE}/v1/audio/speech`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ input: text, voice: "af_heart" }),
  }));
  await new Audio(URL.createObjectURL(await res.blob())).play();
}

// Giọng nói -> chữ; wavBlob phải là WAV 16 kHz, mono, 16-bit
async function transcribe(wavBlob) {
  const form = new FormData();
  form.append("file", wavBlob, "speech.wav");
  const res = await check(await fetch(`${BASE}/v1/audio/transcriptions`, { method: "POST", body: form }));
  return (await res.json()).text;
}
```

Lưu ý:

- `MediaRecorder` của trình duyệt không ghi ra WAV, nên phải chuyển định dạng trước khi gửi.
- Trang web chạy HTTPS có thể bị trình duyệt chặn khi gọi địa chỉ `http://`.
- App Android gọi địa chỉ `http://` cần cho phép cleartext traffic trong cấu hình của app đó.

## 8. Gọi nhiều yêu cầu cùng lúc

- Mỗi API âm thanh xử lý lần lượt từng yêu cầu, tối đa 4 yêu cầu đang chạy và chờ. Yêu cầu thứ 5 nhận lỗi `503`.
- Hai API âm thanh có hàng đợi và engine riêng, nên gọi API này không làm API kia bị tắt. Khi cùng dùng thêm model chat, máy cần nhiều RAM hơn.
- Lần gọi đầu chậm hơn vì phải nạp model. Khi app chạy nền, Android có thể giải phóng model đọc; lần gọi sau sẽ tự nạp lại.
- Khi nhận `503` có header `Retry-After`, đợi đúng số giây đó rồi gọi lại.

## 9. Lỗi

Mọi lỗi của các API `/v1/...` có dạng:

```json
{"error":{"message":"...","type":"invalid_request_error","param":"voice","code":"voice_not_found"}}
```

Trong code, hãy dựa vào `code`, vì nội dung `message` có thể thay đổi.

**Chung cho hai API âm thanh**

| Mã | HTTP | Cách xử lý |
| :--- | :---: | :--- |
| `invalid_request` | 400 | Kiểm tra lại định dạng yêu cầu |
| `unsupported_response_format` | 400 | Dùng định dạng có trong bảng của API đó |
| `model_not_found` | 404 | Lấy đúng `id` từ `/v1/models` |

**Giọng nói → chữ**

| Mã | HTTP | Cách xử lý |
| :--- | :---: | :--- |
| `invalid_audio` | 400 | Chuyển file sang WAV 16 kHz, mono, 16-bit |
| `invalid_language`, `unsupported_language` | 400 | Dùng mã 2 chữ mà model hỗ trợ, hoặc bỏ trường này |
| `file_too_large` | 413 | Chia nhỏ file |
| `transcription_error` | 500 | Gọi lại; nếu còn lỗi, xem **Server Logs** trong app |
| `asr_busy`, `asr_interrupted` | 503 | Đợi theo `Retry-After` rồi gọi lại |
| `asr_model_not_downloaded`, `no_default_asr_model` | 503 | Tải model, hoặc ghi rõ `model` |
| `asr_unavailable` | 503 | Engine không chạy được trên máy; thử mở lại app |

**Chữ → giọng nói**

| Mã | HTTP | Cách xử lý |
| :--- | :---: | :--- |
| `invalid_input` | 400 | `input` trống hoặc không có gì để đọc |
| `input_too_long` | 400 | Chia thành các phần dưới 4096 ký tự |
| `invalid_speed` | 400 | Dùng số từ 0.25 đến 4 |
| `voice_not_found` | 400 | Chọn một giọng được liệt kê trong `message` |
| `speech_error` | 500 | Gọi lại; nếu còn lỗi, xem **Server Logs** trong app |
| `tts_busy`, `tts_interrupted` | 503 | Đợi theo `Retry-After` rồi gọi lại |
| `tts_model_not_downloaded` | 503 | Tải model Kokoro trong app |
| `tts_unavailable` | 503 | Engine không chạy được trên máy; thử mở lại app |

**Chat**

| Mã | HTTP | Cách xử lý |
| :--- | :---: | :--- |
| `model_not_loaded` | 400 | Nạp model chat trong app |
| `model_not_found` | 400 | `model` phải trùng model đang nạp |
| `invalid_request`, `invalid_messages` | 400 | Kiểm tra `messages`, tin cuối phải là `user` |
| `unsupported_modality` | 400 | Model này không nhận ảnh |
| `invalid_image`, `image_too_large` | 400 | Dùng ảnh base64 JPEG, PNG hoặc WebP dưới 8 MB |
| `context_length_exceeded` | 400 | Rút ngắn hội thoại, hoặc tăng **Max tokens** trong app |
| `inference_error` | 500 | Gọi lại, hoặc nạp lại model |

**Không kết nối được?** Kiểm tra server đang chạy, hai thiết bị cùng Wi-Fi, đã bật **Allow LAN access** và đã cho phép quyền mạng nội bộ.

## 10. Điều khiển app từ xa: `/api/v1/...`

Nhóm API này **tắt mặc định**. Để dùng:

1. Trong màn hình Local API Server, bật mục **Remote Control API**.
2. Gọi qua Wi-Fi thì bật thêm **Allow Remote Control over LAN**. Nếu không, chỉ gọi được từ chính điện thoại hoặc qua `adb forward`.
3. Chép token hiện ở đó và gửi kèm mỗi lần gọi. Giữ kín token này.

```bash
TOKEN=<token trong app>
curl $BASE/api/v1/status -H "Authorization: Bearer $TOKEN"

# Nạp model chat
curl -X POST $BASE/api/v1/models/load \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"model":"Gemma-4-E2B-it"}'
```

| Phương thức | Đường dẫn | Chức năng |
| :--- | :--- | :--- |
| `GET` | `/api/v1/status` | Trạng thái server và model đang nạp |
| `GET` | `/api/v1/diagnostics` | RAM, pin, nhiệt độ, tốc độ xử lý |
| `GET` | `/api/v1/logs?tail=50` | Xem nhật ký |
| `DELETE` | `/api/v1/logs` | Xoá nhật ký |
| `GET` | `/api/v1/models?downloaded=true` | Danh sách model |
| `GET` | `/api/v1/models/{name}` | Chi tiết một model |
| `POST` | `/api/v1/models/load` | Nạp model chat: `{"model":"..."}`, tuỳ chọn `task_id`, `force` |
| `POST` | `/api/v1/models/unload` | Gỡ model chat khỏi RAM |
| `POST` | `/api/v1/models/reload` | Nạp lại model chat |
| `GET` | `/api/v1/models/{name}/config` | Xem cấu hình model và các giá trị cho phép |
| `PATCH` | `/api/v1/models/{name}/config` | Sửa: `{"values":{"temperature":0.7},"auto_reload":true}` |
| `POST` | `/api/v1/models/{name}/config/reset` | Trả cấu hình về mặc định |
| `GET` | `/api/v1/tasks` | Danh sách tính năng trong app |
| `GET`, `PUT`, `DELETE` | `/api/v1/tasks/{taskId}/system-prompt` | Xem, đặt (`{"system_prompt":"..."}`), xoá lời nhắc hệ thống |
| `GET`, `PATCH` | `/api/v1/settings` | Xem, sửa `theme` (`auto`, `light`, `dark`) và `analytics_enabled` |
| `GET`, `PUT`, `DELETE` | `/api/v1/settings/hf-token` | Xem trạng thái, đặt (`{"token":"..."}`), xoá token Hugging Face |
| `GET`, `DELETE` | `/api/v1/settings/text-input-history` | Xem, xoá lịch sử nhập |

Tên model có dấu cách phải mã hoá trong đường dẫn, ví dụ `Kokoro%2082M%20(TTS)`. Nhóm API này không gọi được từ trình duyệt và không tải model được; việc tải vẫn làm trong app.

| Mã lỗi | HTTP | Nguyên nhân |
| :--- | :---: | :--- |
| `unauthorized` | 401 | Thiếu hoặc sai token |
| `remote_control_disabled` | 403 | Chưa bật Remote Control |
| `lan_remote_control_disabled` | 403 | Chưa cho phép gọi qua LAN |
| `cors_not_allowed` | 403 | Gọi từ trình duyệt |
| `invalid_request` | 400 | Yêu cầu sai hoặc thiếu trường |
| `model_not_downloaded`, `unsupported_runtime`, `model_not_loaded` | 400 | Model chưa tải, không dùng làm model chat được, hoặc chưa nạp |
| `model_not_found`, `task_not_found` | 404 | Sai tên |
| `busy` | 409 | Model đang bận, thử lại sau |
| `config_validation_error` | 422 | Giá trị cấu hình không hợp lệ |
| `internal_error` | 500 | Lỗi trong app |
