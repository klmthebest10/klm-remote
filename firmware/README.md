# KLM IR Hub (ESP32)

IR blaster luar untuk HP yang tidak punya IR blaster bawaan. HP mengirim perintah lewat Wi-Fi ke ESP32, lalu ESP32 memancarkan sinyal infra merah ke TV.

## Bahan (± Rp 40–60 ribu)

- ESP32 DevKit (ESP32-WROOM-32, 30/38 pin)
- 1–2 LED IR 940 nm (5 mm)
- Transistor NPN 2N2222 / S8050 / BC547
- Resistor 1 kΩ (basis) dan 33–47 Ω (LED)
- Opsional: penerima IR VS1838B / TSOP38238 untuk fitur **belajar dari remote asli**

## Rangkaian

```
GPIO 4 ──[1k]── Basis NPN
                Emitor ── GND
                Kolektor ── Katoda LED IR (kaki pendek)
5V (VIN) ──[39Ω]── Anoda LED IR (kaki panjang)

VS1838B:  OUT → GPIO 14,  GND → GND,  VCC → 3V3   (opsional)
```

Tanpa transistor (jarak ±1 m saja): GPIO 4 → resistor 100 Ω → anoda LED, katoda → GND.

## Pasang firmware

**Cara mudah (tanpa Arduino IDE):** pakai file `KLM-IR-Hub-ESP32.bin`.
1. Buka https://web.esphome.io di Chrome PC, colok ESP32 lewat USB.
2. Connect → Install → pilih `KLM-IR-Hub-ESP32.bin` (file gabungan, offset 0x0).

Atau dengan esptool: `esptool.py --chip esp32 write_flash 0x0 KLM-IR-Hub-ESP32.bin`

**Lewat Arduino IDE:** board ESP32 versi 2.0.x, library **IRremoteESP8266**, buka `klm-ir-hub/klm-ir-hub.ino`, upload.

## Pertama kali

1. ESP32 membuat hotspot **KLM-IR-Hub** (sandi `klmremote`).
2. Sambungkan HP ke hotspot itu, buka **http://192.168.4.1**.
3. Bisa langsung dipakai (IP `192.168.4.1`), atau isi Wi-Fi rumah supaya HP tetap bisa internetan.
4. Di KLM Remote: Atur › IR Blaster › ESP32, isi IP-nya, tekan **Tes koneksi**.

## Posisi

Sensor IR TV biasanya di bingkai bawah (sering pojok kanan bawah). Arahkan LED lurus ke sensor itu, jarak 1–5 m dengan transistor. Bisa juga ESP32 ditempel di bawah TV dengan LED menghadap sensor, jadi HP bebas dipakai dari mana saja.

## Tes cepat

Buka `http://IP-ESP32/nec?code=20DF10EF` → TV LG mati/nyala.
