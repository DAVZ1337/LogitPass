# LogitPass: reglas de ofuscación/minificación de la versión release.
# Las librerías (Compose, Room, coroutines, biometría) aportan sus propias
# reglas de consumidor; aquí solo se protege lo propio que se accede por
# reflexión o desde el manifiesto.

# Servicio y actividad de autorrelleno referenciados desde el manifiesto.
-keep class com.example.autofill.LogitAutofillService { *; }
-keep class com.example.autofill.AutofillPickerActivity { *; }
-keep class com.example.MainActivity { *; }

# Entidades y DAO de Room (la generación de código ya emite keeps, esto es cinturón y tirantes).
-keep class com.example.data.local.** { *; }

# Sin nombres de fichero ni líneas en trazas de la versión publicada.
-renamesourcefileattribute SourceFile
