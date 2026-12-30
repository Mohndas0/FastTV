package com.fasttv.app.fastlink

/**
 * Self-contained, mobile-friendly RTL Arabic Web Setup page served at `GET /setup`.
 * SECURITY: Never accepts, pre-fills, or embeds any saved API keys, tokens, bridge URL, or PIN.
 */
internal object FastLinkSetupPage {
    fun buildHtml(deviceName: String = "Fast TV"): String {
        val safeDeviceName = escapeHtml(deviceName.trim().ifBlank { "Fast TV" })
        return """<!DOCTYPE html>
<html lang="ar" dir="rtl">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<meta name="theme-color" content="#000000">
<title>إعداد $safeDeviceName — FastLink</title>
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  body {
    background: #000000;
    color: #E6E6EA;
    font-family: system-ui, -apple-system, "Segoe UI", Tahoma, Arial, sans-serif;
    min-height: 100vh;
    padding: 20px 14px 36px;
    line-height: 1.5;
  }
  .wrap {
    max-width: 480px;
    margin: 0 auto;
  }
  .card {
    background: #09090B;
    border: 1px solid #1F1F24;
    border-radius: 16px;
    padding: 22px 18px;
  }
  .brand {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    margin-bottom: 14px;
    padding-bottom: 14px;
    border-bottom: 1px solid #1F1F24;
  }
  .title {
    font-size: 20px;
    font-weight: 700;
    color: #E6E6EA;
  }
  .subtitle {
    font-size: 13px;
    color: #8A8F98;
    margin-top: 2px;
  }
  .badge {
    background: rgba(212, 163, 89, 0.14);
    border: 1px solid rgba(212, 163, 89, 0.45);
    color: #D4A359;
    font-size: 12px;
    font-weight: 700;
    padding: 4px 10px;
    border-radius: 8px;
    white-space: nowrap;
  }
  .note {
    font-size: 13px;
    color: #8A8F98;
    margin-bottom: 18px;
  }
  .field {
    margin-bottom: 15px;
  }
  label {
    display: block;
    font-size: 13px;
    font-weight: 600;
    color: #E6E6EA;
    margin-bottom: 6px;
  }
  .opt {
    color: #8A8F98;
    font-weight: 400;
  }
  input[type="text"] {
    width: 100%;
    min-height: 48px;
    padding: 12px 14px;
    background: #000000;
    border: 1px solid #1F1F24;
    border-radius: 10px;
    color: #E6E6EA;
    font-size: 16px;
    outline: none;
    direction: ltr;
    text-align: left;
    transition: border-color 0.15s ease;
  }
  input[type="text"]:focus {
    border-color: #D4A359;
  }
  input[type="text"]::placeholder {
    color: #5C616B;
  }
  #pin {
    font-size: 22px;
    font-weight: 700;
    letter-spacing: 6px;
    text-align: center;
    border-color: rgba(212, 163, 89, 0.45);
  }
  .check-row {
    display: flex;
    align-items: center;
    gap: 8px;
    margin-top: 8px;
    font-size: 12px;
    color: #8A8F98;
    cursor: pointer;
  }
  .check-row input {
    width: 18px;
    height: 18px;
    accent-color: #D4A359;
  }
  button {
    width: 100%;
    min-height: 50px;
    margin-top: 8px;
    background: #D4A359;
    color: #050505;
    border: none;
    border-radius: 12px;
    font-size: 16px;
    font-weight: 700;
    cursor: pointer;
  }
  button:disabled {
    opacity: 0.6;
    cursor: not-allowed;
  }
  .status {
    display: none;
    margin-top: 16px;
    padding: 12px 14px;
    border-radius: 10px;
    font-size: 14px;
    font-weight: 600;
    line-height: 1.5;
    word-break: break-word;
  }
  .status.ok {
    display: block;
    background: rgba(46, 184, 134, 0.14);
    border: 1px solid rgba(46, 184, 134, 0.5);
    color: #2EB886;
  }
  .status.err {
    display: block;
    background: rgba(217, 72, 72, 0.14);
    border: 1px solid rgba(217, 72, 72, 0.5);
    color: #F07171;
  }
  .hint {
    margin-top: 14px;
    font-size: 12px;
    color: #8A8F98;
    text-align: center;
  }
</style>
</head>
<body>
<div class="wrap">
  <div class="card">
    <div class="brand">
      <div>
        <div class="title">إعداد المفاتيح السريع</div>
        <div class="subtitle">$safeDeviceName</div>
      </div>
      <div class="badge">FastLink</div>
    </div>

    <p class="note">
      أدخل رمز PIN الظاهر على التلفاز، ثم الصق فقط الحقول التي تريد إضافتها أو تحديثها. الحقول الفارغة لن تمسح الإعدادات المحفوظة مسبقاً.
    </p>

    <form id="setupForm" autocomplete="off" novalidate>
      <div class="field">
        <label for="pin">رمز PIN الظاهر على التلفاز (4 أرقام - مطلوب)</label>
        <input id="pin" name="pin" type="text" inputmode="numeric" pattern="[0-9]{4}" maxlength="4" required placeholder="0000" autocomplete="off" spellcheck="false">
      </div>

      <div class="field">
        <label for="subdlApiKey">مفتاح SubDL API <span class="opt">(اختياري)</span></label>
        <input id="subdlApiKey" name="subdlApiKey" type="text" autocomplete="off" spellcheck="false" placeholder="اتركه فارغاً للإبقاء على الحالي">
      </div>

      <div class="field">
        <label for="openSubtitlesApiKey">مفتاح OpenSubtitles API <span class="opt">(اختياري)</span></label>
        <input id="openSubtitlesApiKey" name="openSubtitlesApiKey" type="text" autocomplete="off" spellcheck="false" placeholder="اتركه فارغاً للإبقاء على الحالي">
      </div>

      <div class="field">
        <label for="openSubtitlesBridgeUrl">رابط جسر OpenSubtitles <span class="opt">(اختياري)</span></label>
        <input id="openSubtitlesBridgeUrl" name="openSubtitlesBridgeUrl" type="text" inputmode="url" autocomplete="off" spellcheck="false" placeholder="https://fastsub-bridge.example.workers.dev">
        <label class="check-row" for="clearBridge">
          <input id="clearBridge" type="checkbox">
          <span>إعادة جسر OpenSubtitles للاتصال المباشر (مسح الرابط المحفوظ)</span>
        </label>
      </div>

      <div class="field">
        <label for="geminiApiKey">مفتاح Gemini AI API <span class="opt">(اختياري)</span></label>
        <input id="geminiApiKey" name="geminiApiKey" type="text" autocomplete="off" spellcheck="false" placeholder="اتركه فارغاً للإبقاء على الحالي">
      </div>

      <div class="field">
        <label for="geminiModel">موديل Gemini <span class="opt">(اختياري)</span></label>
        <input id="geminiModel" name="geminiModel" type="text" autocomplete="off" spellcheck="false" placeholder="gemini-2.5-flash">
      </div>

      <button id="submitBtn" type="submit">حفظ وإرسال إلى التلفاز</button>
    </form>

    <div id="statusBox" class="status" role="status" aria-live="polite"></div>

    <div class="hint">
      لأمانك، لا تعرض هذه الصفحة أي مفاتيح محفوظة مسبقاً على التلفاز.
    </div>
  </div>
</div>

<script>
(function() {
  var form = document.getElementById('setupForm');
  var submitBtn = document.getElementById('submitBtn');
  var statusBox = document.getElementById('statusBox');
  var clearBridgeEl = document.getElementById('clearBridge');
  var optionalFields = [
    'subdlApiKey',
    'openSubtitlesApiKey',
    'openSubtitlesBridgeUrl',
    'geminiApiKey',
    'geminiModel'
  ];

  function showStatus(kind, text) {
    statusBox.className = 'status ' + kind;
    statusBox.textContent = text;
  }

  form.addEventListener('submit', async function(ev) {
    ev.preventDefault();
    var pin = document.getElementById('pin').value.trim();
    if (pin.length !== 4 || /[^0-9]/.test(pin)) {
      showStatus('err', 'يرجى إدخال رمز PIN المكوّن من 4 أرقام الظاهر على التلفاز.');
      return;
    }

    var payload = { pin: pin };
    for (var i = 0; i < optionalFields.length; i++) {
      var key = optionalFields[i];
      var val = document.getElementById(key).value.trim();
      if (val.length > 0) {
        payload[key] = val;
      }
    }
    if (!Object.prototype.hasOwnProperty.call(payload, 'openSubtitlesBridgeUrl') && clearBridgeEl.checked) {
      payload.openSubtitlesBridgeUrl = '';
    }

    submitBtn.disabled = true;
    submitBtn.textContent = 'جارٍ الإرسال...';
    statusBox.className = 'status';
    statusBox.textContent = '';

    try {
      var resp = await fetch('/api/v1/config/keys', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload)
      });
      var rawText = await resp.text();
      var data = null;
      try {
        data = rawText ? JSON.parse(rawText) : null;
      } catch (parseErr) {
        data = null;
      }

      if (resp.ok) {
        showStatus('ok', 'تم إرسال وحفظ الإعدادات على التلفاز بنجاح ✓');
        form.reset();
      } else if (resp.status === 403) {
        showStatus('err', 'رمز PIN غير صحيح أو منتهي الصلاحية — قم بتوليد رمز جديد من شاشة التلفاز.');
      } else {
        var detail = (data && data.message) ? data.message : (rawText || ('HTTP ' + resp.status));
        showStatus('err', 'تعذّر حفظ الإعدادات: ' + detail);
      }
    } catch (netErr) {
      showStatus('err', 'تعذّر الاتصال بالتلفاز. تأكد أن الهاتف والتلفاز على نفس شبكة Wi-Fi.');
    } finally {
      submitBtn.disabled = false;
      submitBtn.textContent = 'حفظ وإرسال إلى التلفاز';
    }
  });
})();
</script>
</body>
</html>"""
    }

    private fun escapeHtml(input: String): String = buildString(input.length) {
        for (ch in input) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }
}
