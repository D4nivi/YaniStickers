# Avisos de terceros y recursos externos

El código fuente original de **YaniStickers** se distribuye bajo la licencia **PolyForm Noncommercial License 1.0.0** (véase [`LICENSE`](LICENSE) y [`NOTICE`](NOTICE)).

Los recursos creativos y dependencias listados a continuación **no están cubiertos** por la licencia del código de YaniStickers y conservan los derechos, licencias y restricciones de sus respectivos autores.

---

## Recursos gráficos, tipográficos y de audio

- **Logo e icono de la aplicación**
  - Archivos: `app/src/main/res/drawable-nodpi/app_logo.webp`, `app/src/main/res/drawable-nodpi/ic_launcher_foreground.webp` e iconos en `app/src/main/res/mipmap-*/`
  - Autor: **[@sankakuhead](https://x.com/sankakuhead)**
  - Términos: Derechos reservados a su autor. Excluido de la licencia del código; no debe reutilizarse ni redistribuirse por separado como obra propia o con fines comerciales.

- **Ilustración de gatitas**
  - Archivo: `app/src/main/res/drawable-nodpi/gatitas.jpg`
  - Autor: **[@qq_tatsumi](https://x.com/qq_tatsumi)**
  - Términos: Derechos reservados a su autor. Excluida de la licencia del código; no debe reutilizarse ni redistribuirse por separado como obra propia o con fines comerciales.

- **Tipografía "Vanilla Caramel"**
  - Archivo: `app/src/main/res/font/vanilla_caramel.otf`
  - Autor: **Rahmad Hidayat (Appleberry Studio)**
  - Términos: Fuente gratuita únicamente para **uso personal / no comercial**. Queda excluida de la licencia del código; cualquier uso comercial o redistribución fuera de los términos de su autor requiere permiso o licencia comercial del titular.

- **Audio de efecto ("miau")**
  - Archivo: `app/src/main/res/raw/miau.mp3`
  - Términos: Recurso de audio excluido de la licencia del código fuente; sujeto a los términos de su fuente original.

- **Logotipo de WhatsApp**
  - Archivo: `app/src/main/res/drawable/ic_whatsapp_logo.xml`
  - Titular: **WhatsApp LLC / Meta Platforms, Inc.**
  - Términos: Marca y elemento gráfico sujeto a las directrices de uso de marca de WhatsApp.

---

## Código y dependencias de terceros

- **libwebp**
  - Ubicación: `app/src/main/cpp/third_party/libwebp/`
  - Copyright: `Copyright (c) 2010, Google Inc. All rights reserved.`
  - Licencia: **BSD-3-Clause** — texto completo en [`app/src/main/cpp/third_party/libwebp/COPYING`](app/src/main/cpp/third_party/libwebp/COPYING) y concesión adicional de patentes en [`app/src/main/cpp/third_party/libwebp/PATENTS`](app/src/main/cpp/third_party/libwebp/PATENTS).

- **libopus (1.5.2)**
  - Ubicación: `app/src/main/cpp/third_party/libopus/`
  - Copyright: `Copyright 2001-2023 Xiph.Org, Skype Limited, Octasic, Jean-Marc Valin, Timothy B. Terriberry, CSIRO, Gregory Maxwell, Mark Borgerding, Erik de Castro Lopo, Mozilla, Amazon.`
  - Licencia: **BSD-3-Clause** — texto completo y enlaces de concesión de patentes en [`app/src/main/cpp/third_party/libopus/COPYING`](app/src/main/cpp/third_party/libopus/COPYING).

- **Dependencias Android / Kotlin / Jetpack / Coil** (declaradas en `gradle/libs.versions.toml`)
  - **AndroidX** (`androidx.core:core-ktx`, `androidx.lifecycle:*`, `androidx.activity:activity-compose`), **Jetpack Compose** y **Material 3**: licencia **Apache License 2.0**.
  - **Coil 3** (`io.coil-kt.coil3:coil-compose`, `io.coil-kt.coil3:coil-gif`): licencia **Apache License 2.0**.
  - **JUnit 4** (solo tests): licencia **Eclipse Public License 1.0**.
  - **org.json** (solo tests): licencia **JSON License**.
