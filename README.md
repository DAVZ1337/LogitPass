# 🔐 LogitPass
[🌐PAGINA WEB](https://logitpass.plazad418.workers.dev/)

**Gestor de contraseñas de código abierto para Android.**

LogitPass es un proyecto centrado en la privacidad, el almacenamiento local y la protección de credenciales. Su objetivo es ofrecer una forma sencilla de gestionar contraseñas desde Android, sin depender de una cuenta en la nube.

## ✨ Características

- 🔒 **Bóveda de contraseñas:** organiza tus credenciales desde la aplicación.
- 🛡️ **Protección mediante contraseña maestra:** acceso protegido a la bóveda.
- 👆 **Desbloqueo biométrico:** acceso mediante biometría en dispositivos compatibles.
- 🎲 **Generador de contraseñas:** crea contraseñas nuevas desde la aplicación.
- 🔎 **Auditoría de seguridad:** herramientas para revisar la seguridad de las credenciales.
- 📱 **Autorrelleno:** funciones de asistencia al introducir credenciales, según la compatibilidad.
- 💾 **Enfoque local:** diseñado para priorizar la privacidad y reducir la dependencia de servicios externos.
- 🚫 **Sin internet:** la app no declara permiso de red ni incluye librerías de red o Firebase.
- ⏱️ **Auto-bloqueo:** por inactividad y al pasar a segundo plano, con bloqueo de capturas de pantalla.
- 📤 **Exportación cifrada:** copia de la bóveda protegida con contraseña propia, importable en otro dispositivo.

## 📥 Descargar

Consulta la sección **Releases** para encontrar las versiones publicadas y sus archivos de instalación.

👉 [Ver versiones y descargas](https://github.com/DAVZ1337/LogitPass/releases)

## 🧪 Estado del proyecto

La versión **2.6.0** es la primera versión estable endurecida: biometría con Android Keystore, bóveda fuera de copias de seguridad automáticas, cambio de contraseña sin pérdida de datos, autorrelleno estricto y exportación cifrada real, sin cambiar el diseño de la app.

**Importante:** no se ha presentado como una aplicación sometida a una auditoría de seguridad independiente. Mantén una copia segura de tus credenciales importantes y no olvides tu contraseña maestra: sin ella no hay recuperación posible.

## ⚠️ Instalación y firma

Los APK de **Releases** los compila GitHub Actions. Si el repositorio no tiene configurados los secretos de firma de publicación (`KEYSTORE_BASE64`, `STORE_PASSWORD`, `KEY_PASSWORD`), el APK se firma con una clave debug estable de CI y **puede no instalarse encima de versiones anteriores firmadas con otra clave** (por ejemplo la 2.5.0 distribuida fuera de GitHub). Si Android pide desinstalar antes, ten en cuenta que desinstalar borra la bóveda: apunta o exporta tus credenciales antes de hacerlo.

## 🔓 Código abierto

El código fuente está disponible públicamente en GitHub. Puedes revisarlo, informar de errores y proponer mejoras mediante los mecanismos del repositorio.

## 🐛 Informar de errores

Si encuentras un fallo o tienes una sugerencia, abre una incidencia en la pestaña **Issues** del repositorio e incluye los pasos necesarios para reproducir el problema, sin compartir contraseñas ni datos privados.

## 🎯 Objetivo

Crear una herramienta de gestión de contraseñas sencilla, accesible y centrada en la privacidad, mejorándola progresivamente mediante el desarrollo y la revisión del código.

---

**LogitPass — privacidad, control y seguridad en tus manos.**
