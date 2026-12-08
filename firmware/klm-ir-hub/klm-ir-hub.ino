/*
  KLM IR Hub — firmware ESP32 untuk KLM Remote
  ------------------------------------------------
  Menerima perintah dari aplikasi KLM Remote lewat Wi-Fi, lalu memancarkan
  sinyal infra merah ke TV lewat LED IR.

  Rangkaian (lihat README.md):
    GPIO 4  -> resistor 1k -> basis transistor NPN (2N2222 / S8050)
               emitor -> GND, kolektor -> katoda LED IR
               anoda LED IR -> resistor 33-47 ohm -> 5V (VIN)
    GPIO 14 <- OUT penerima IR VS1838B / TSOP38238 (opsional, untuk fitur belajar)
    GPIO 2  -> LED biru onboard (indikator kirim)

  Pertama kali menyala: buat hotspot "KLM-IR-Hub" (sandi: klmremote).
  Buka http://192.168.4.1 untuk mengisi Wi-Fi rumah. Setelah tersambung,
  alat bisa dibuka di http://klm-ir.local atau IP yang dibagi router.

  Endpoint (semua mengizinkan CORS):
    GET  /info                      -> status alat
    GET  /nec?code=20DF10EF         -> kirim kode NEC 32-bit (hex)
    POST /raw  freq=38000&data=...  -> kirim durasi mentah (mikrodetik, dipisah koma)
    GET  /learn/start               -> mulai belajar (20 detik)
    GET  /learn/get                 -> hasil belajar
    GET  /wifi?ssid=..&pass=..      -> simpan Wi-Fi lalu restart
    GET  /reset                     -> hapus Wi-Fi tersimpan
*/
#include <WiFi.h>
#include <WebServer.h>
#include <ESPmDNS.h>
#include <Preferences.h>
#include <IRremoteESP8266.h>
#include <IRsend.h>
#include <IRrecv.h>
#include <IRutils.h>

#define FW_VERSION   "1.0"
#define IR_LED_PIN   4
#define IR_RECV_PIN  14
#define STATUS_LED   2
#define AP_SSID      "KLM-IR-Hub"
#define AP_PASS      "klmremote"
#define HOSTNAME     "klm-ir"
#define MAX_RAW      1024

IRsend irsend(IR_LED_PIN);
IRrecv irrecv(IR_RECV_PIN, 1024, 50, true);
decode_results results;
WebServer server(80);
Preferences prefs;

bool apMode = false;
bool learning = false;
unsigned long learnUntil = 0;
String learned = "";
uint16_t rawBuf[MAX_RAW];

void cors() {
  server.sendHeader("Access-Control-Allow-Origin", "*");
  server.sendHeader("Access-Control-Allow-Methods", "GET,POST,OPTIONS");
  server.sendHeader("Access-Control-Allow-Headers", "Content-Type");
  server.sendHeader("Access-Control-Allow-Private-Network", "true");
}

void sendJson(int code, const String &body) {
  cors();
  server.send(code, "application/json", body);
}

void blinkLed() {
  digitalWrite(STATUS_LED, HIGH);
  delay(25);
  digitalWrite(STATUS_LED, LOW);
}

String ipString() {
  return apMode ? WiFi.softAPIP().toString() : WiFi.localIP().toString();
}

void handleInfo() {
  String s = "{\"ok\":true,\"name\":\"KLM IR Hub\",\"ver\":\"" FW_VERSION "\",\"ip\":\"" + ipString() +
             "\",\"mode\":\"" + String(apMode ? "ap" : "sta") + "\",\"ssid\":\"" +
             String(apMode ? AP_SSID : WiFi.SSID().c_str()) + "\",\"rssi\":" + String(apMode ? 0 : WiFi.RSSI()) +
             ",\"learn\":true}";
  sendJson(200, s);
}

void handleNec() {
  String c = server.arg("code");
  c.trim();
  c.replace("0x", "");
  c.replace("0X", "");
  if (c.length() == 0 || c.length() > 16) {
    sendJson(400, "{\"ok\":false,\"err\":\"kode tidak valid\"}");
    return;
  }
  uint64_t v = strtoull(c.c_str(), nullptr, 16);
  uint16_t bits = server.hasArg("bits") ? server.arg("bits").toInt() : 32;
  uint16_t rep = server.hasArg("repeat") ? server.arg("repeat").toInt() : 1;
  irsend.sendNEC(v, bits, rep);
  blinkLed();
  sendJson(200, "{\"ok\":true,\"sent\":\"" + c + "\"}");
}

void handleRaw() {
  uint32_t freq = server.hasArg("freq") ? server.arg("freq").toInt() : 38000;
  if (freq < 20000 || freq > 60000) freq = 38000;
  String d = server.arg("data");
  uint16_t n = 0;
  int start = 0;
  int len = d.length();
  while (start < len && n < MAX_RAW) {
    int comma = d.indexOf(',', start);
    if (comma < 0) comma = len;
    long v = d.substring(start, comma).toInt();
    if (v > 65000) v = 65000;
    if (v < 1) v = 1;
    rawBuf[n++] = (uint16_t)v;
    start = comma + 1;
  }
  if (n < 2) {
    sendJson(400, "{\"ok\":false,\"err\":\"data kosong\"}");
    return;
  }
  irsend.sendRaw(rawBuf, n, (uint16_t)(freq / 1000));
  blinkLed();
  sendJson(200, "{\"ok\":true,\"n\":" + String(n) + "}");
}

void handleLearnStart() {
  learned = "";
  learning = true;
  learnUntil = millis() + 20000;
  irrecv.enableIRIn();
  sendJson(200, "{\"ok\":true,\"msg\":\"arahkan remote asli ke penerima lalu tekan tombol\"}");
}

void handleLearnGet() {
  if (learned.length()) {
    sendJson(200, learned);
  } else {
    sendJson(200, String("{\"ok\":false,\"learning\":") + (learning ? "true" : "false") + "}");
  }
}

void pollLearn() {
  if (!learning) return;
  if (millis() > learnUntil) {
    learning = false;
    irrecv.disableIRIn();
    return;
  }
  if (irrecv.decode(&results)) {
    uint16_t *raw = resultToRawArray(&results);
    uint16_t n = getCorrectedRawLength(&results);
    String s = "{\"ok\":true,\"freq\":38000,\"protocol\":\"" + typeToString(results.decode_type) +
               "\",\"hex\":\"" + resultToHexidecimal(&results) + "\",\"data\":[";
    for (uint16_t i = 0; i < n; i++) {
      if (i) s += ",";
      s += String(raw[i]);
    }
    s += "]}";
    delete[] raw;
    learned = s;
    learning = false;
    irrecv.resume();
    irrecv.disableIRIn();
    blinkLed();
  }
}

void handleWifi() {
  String ssid = server.arg("ssid");
  String pass = server.arg("pass");
  if (!ssid.length()) {
    sendJson(400, "{\"ok\":false,\"err\":\"ssid kosong\"}");
    return;
  }
  prefs.putString("ssid", ssid);
  prefs.putString("pass", pass);
  cors();
  server.send(200, "text/html", "<meta name=viewport content='width=device-width'><body style='font-family:sans-serif;padding:20px'><h2>Tersimpan</h2><p>KLM IR Hub restart dan menyambung ke <b>" + ssid + "</b>. Setelah itu buka <b>http://klm-ir.local</b> atau cek IP di router.</p></body>");
  delay(800);
  ESP.restart();
}

void handleReset() {
  prefs.clear();
  sendJson(200, "{\"ok\":true,\"msg\":\"Wi-Fi dihapus, restart ke mode hotspot\"}");
  delay(500);
  ESP.restart();
}

const char PAGE[] PROGMEM = R"HTML(<!DOCTYPE html><html lang=id><head><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1">
<title>KLM IR Hub</title><style>body{font-family:system-ui,sans-serif;background:#e9e1cf;color:#2a2723;margin:0;padding:20px;max-width:420px}
h1{font-size:22px}.card{background:#fffaf0;border-radius:14px;padding:14px;margin:12px 0}input,button{font-size:16px;padding:10px;border-radius:10px;width:100%;margin:4px 0;box-sizing:border-box}
input{border:2px solid #cfc5ae}button{background:#2f6f8f;color:#fff;border:0;font-weight:700}.pw{background:#c8372d}code{background:#eee;padding:2px 4px}</style></head><body>
<h1>KLM IR Hub</h1><div class=card id=st>Memuat status…</div>
<div class=card><b>Tes kirim</b><input id=code value="20DF10EF"><button class=pw onclick="send()">Kirim kode NEC (POWER LG)</button><p id=r></p></div>
<div class=card><b>Wi-Fi rumah</b><form action=/wifi><input name=ssid placeholder="Nama Wi-Fi"><input name=pass type=password placeholder="Sandi Wi-Fi"><button>Simpan &amp; restart</button></form></div>
<div class=card>Di aplikasi KLM Remote: Atur &rsaquo; Hub IR &rsaquo; ESP32, isi IP alat ini.</div>
<script>fetch('/info').then(r=>r.json()).then(j=>{st.innerHTML='IP: <code>'+j.ip+'</code><br>Mode: '+(j.mode=='ap'?'Hotspot '+j.ssid:'Wi-Fi '+j.ssid)+'<br>Versi '+j.ver});
function send(){fetch('/nec?code='+encodeURIComponent(code.value)).then(r=>r.json()).then(j=>r.textContent=j.ok?'Terkirim ✓':'Gagal: '+j.err)}</script></body></html>)HTML";

void handleRoot() {
  cors();
  server.send_P(200, "text/html", PAGE);
}

void startAP() {
  apMode = true;
  WiFi.mode(WIFI_AP);
  WiFi.softAP(AP_SSID, AP_PASS);
  Serial.printf("Mode hotspot: %s / %s  ->  http://%s\n", AP_SSID, AP_PASS, WiFi.softAPIP().toString().c_str());
}

void setup() {
  Serial.begin(115200);
  pinMode(STATUS_LED, OUTPUT);
  irsend.begin();
  prefs.begin("klmir", false);

  String ssid = prefs.getString("ssid", "");
  String pass = prefs.getString("pass", "");
  if (ssid.length()) {
    WiFi.mode(WIFI_STA);
    WiFi.setHostname(HOSTNAME);
    WiFi.begin(ssid.c_str(), pass.c_str());
    Serial.printf("Menyambung ke %s", ssid.c_str());
    unsigned long t = millis();
    while (WiFi.status() != WL_CONNECTED && millis() - t < 20000) {
      delay(400);
      Serial.print(".");
      digitalWrite(STATUS_LED, !digitalRead(STATUS_LED));
    }
    digitalWrite(STATUS_LED, LOW);
    Serial.println();
    if (WiFi.status() == WL_CONNECTED) {
      Serial.printf("Tersambung. IP: %s  ->  http://%s.local\n", WiFi.localIP().toString().c_str(), HOSTNAME);
    } else {
      Serial.println("Gagal menyambung, pindah ke mode hotspot");
      startAP();
    }
  } else {
    startAP();
  }

  if (MDNS.begin(HOSTNAME)) MDNS.addService("http", "tcp", 80);

  server.on("/", HTTP_GET, handleRoot);
  server.on("/info", HTTP_GET, handleInfo);
  server.on("/nec", HTTP_ANY, handleNec);
  server.on("/raw", HTTP_POST, handleRaw);
  server.on("/raw", HTTP_GET, handleRaw);
  server.on("/learn/start", HTTP_ANY, handleLearnStart);
  server.on("/learn/get", HTTP_ANY, handleLearnGet);
  server.on("/wifi", HTTP_ANY, handleWifi);
  server.on("/reset", HTTP_ANY, handleReset);
  server.onNotFound([]() {
    if (server.method() == HTTP_OPTIONS) {
      cors();
      server.send(204);
    } else {
      sendJson(404, "{\"ok\":false,\"err\":\"tidak ada\"}");
    }
  });
  server.begin();
}

void loop() {
  server.handleClient();
  pollLearn();
  if (!apMode && WiFi.status() != WL_CONNECTED) {
    static unsigned long last = 0;
    if (millis() - last > 15000) {
      last = millis();
      WiFi.reconnect();
    }
  }
}
