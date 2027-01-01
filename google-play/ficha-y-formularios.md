# QuickStream en Google Play: textos y formularios

Para copiar y pegar en Play Console. Corresponde a la versión 1.61. Si cambia lo que hace la app con los datos, hay que cambiar también el formulario y la política de privacidad.

## 1. Ficha de Play Store

**Nombre de la aplicación** (máximo 30)

```
QuickStream: directo y amigos
```

**Descripción breve** (máximo 80)

```
Emite tu cámara o tu pantalla con un enlace, llama a tus amigos y graba podcasts
```

**Descripción completa** (máximo 4000)

```
QuickStream convierte tu móvil en una cámara en directo. Empieza a emitir, comparte el enlace y quien lo abra te verá en su navegador, sin instalar nada ni registrarse.

EMITE EN DIRECTO
• Cámara frontal, trasera o la pantalla del móvil, y cambia de una a otra sin cortar.
• Comparte el enlace o su código QR.
• Zoom, linterna, macro y pausa desde la propia imagen.
• Chat en directo con quien te ve, con fotos, audios y reacciones.
• Sigue emitiendo con la app en segundo plano, con los mandos en una notificación.

TAMBIÉN EN OTRAS PLATAFORMAS
• Envía la misma emisión a tu canal de YouTube o de Twitch con tu clave de transmisión.

LLAMA A TUS AMIGOS
• Añádelos con un enlace, un código QR o el código que construyas.
• Haz que salgan contigo en el directo, hasta 8 invitados, o habla con ellos en una llamada privada.
• Comparte la pantalla en la llamada y pon a una persona a pantalla completa.
• Les suena aunque tengan la app cerrada.

ESCRÍBELES CON PRIVACIDAD
• Mensajes, fotos y audios entre amigos cifrados de extremo a extremo.
• Si tu amigo no está conectado, le llegarán cuando vuelva.

GRABA PODCASTS
• Graba solo o con amigos, también con la pantalla bloqueada.
• Recorta el episodio y publícalo con tu cuenta de Spreaker, o compártelo como archivo.

USA TU MICRÓFONO
• Al conectar un micrófono por USB-C, QuickStream lo usa automáticamente.

TÚ DECIDES
• Sin registro y sin anuncios.
• Puedes denunciar y bloquear a cualquiera.
• Puedes borrar todos tus datos desde la app.

QuickStream es para mayores de edad. Necesita conexión a internet: emitir con datos móviles consume bastante. La calidad y el número de personas que pueden verte a la vez dependen de tu conexión.

YouTube, Twitch y Spreaker son marcas de sus propietarios. QuickStream no está afiliada a ellas.
```

**Categoría:** Vídeo: reproductores y editores. **Etiquetas:** las que ofrezca Play Console sobre emisión en directo, videollamadas y podcast.

**Correo de contacto:** el mismo que pongas en `CONTACT_EMAIL` en Render.
**Sitio web:** `https://github.com/FJSSabido/quickstream`
**Política de privacidad:** `https://camstream-9ynp.onrender.com/privacidad`

**Imágenes que pide**

| Imagen | Medidas |
|---|---|
| Icono | 512 × 512, PNG de 32 bits, hasta 1 MB |
| Gráfico destacado | 1024 × 500, JPG o PNG sin transparencia |
| Capturas de móvil | De 2 a 8, en vertical 9:16 (por ejemplo, 1080 × 1920). El lado largo no puede pasar de 2,3 veces el corto |

En las capturas no deben salir personas que no hayan dado permiso, ni enlaces o códigos de amigo reales.

**Notas de la versión**

```
Primera versión en Google Play.
```

## 2. Seguridad de los datos

### Preguntas generales

| Pregunta | Respuesta |
|---|---|
| ¿Recoge o comparte datos de usuario? | **Sí** |
| ¿Se cifran todos los datos en tránsito? | **Sí** |
| ¿Pueden crear una cuenta en la app? | **No**, no hay registro. Si Google considera cuenta la identidad de amigo, la página de borrado ya está hecha |
| ¿Se puede pedir que se borren los datos? | **Sí**: `https://camstream-9ynp.onrender.com/borrar-datos` |
| Revisión de seguridad independiente | **No** |

### Datos que hay que marcar

Todos son **Recogidos**. Finalidad: **Funciones de la aplicación**, más la que se indique.

| Categoría → tipo | Qué es en QuickStream | ¿Compartido? | ¿Efímero? | ¿Obligatorio? |
|---|---|---|---|---|
| Información personal → **Nombre** | El nombre que ven tus amigos y el del chat | **Sí** (por el QR) | No | Opcional |
| Información personal → **ID de usuario** | El código de amigo. Añade *Prevención del fraude, seguridad y cumplimiento* | **Sí** (por el QR) | No | Obligatorio |
| Mensajes → **Otros mensajes en la aplicación** | El chat de los directos y el texto que se denuncia. Añade *Prevención del fraude, seguridad y cumplimiento* | No | No | Opcional |
| Fotos y vídeos → **Fotos** | Fotos del chat de un directo | No | No | Opcional |
| Fotos y vídeos → **Vídeos** | La cámara o la pantalla al emitir o llamar | No | Sí | Opcional |
| Archivos de audio → **Grabaciones de voz o sonido** | El micrófono al emitir o llamar, y los audios del chat de un directo | No | No | Opcional |
| Actividad en la aplicación → **Interacciones con la aplicación** | Las estadísticas del perfil: espectadores, llamadas y expulsiones | No | No | Obligatorio |
| ID de dispositivo u otros → **ID de dispositivo u otros** | El identificador de Firebase para avisar de llamadas y mensajes | No | No | Obligatorio |

### Por qué «Compartido» solo en dos

- Render, Cloudflare, LiveKit y Firebase tratan los datos por encargo nuestro: Google los considera proveedores de servicios y no cuentan como compartir.
- YouTube, Twitch y Spreaker solo reciben algo cuando la persona lo activa.
- Los códigos QR se piden a `api.qrserver.com`, que recibe el enlace, y en el de amigo también el código y el nombre. Con ese servicio no hay un contrato de encargo, así que lo prudente es declararlo. Si la app dibujara el QR ella misma, los dos pasarían a «No».

### Datos que NO hay que marcar

- **Ubicación:** no se pide ni se calcula a partir de la IP.
- **Contactos, calendario, archivos, salud, finanzas, historial web, apps instaladas:** no se usan.
- **Registros de fallos y diagnóstico:** la app no los envía.
- **Mensajes, fotos y audios entre amigos:** van cifrados de extremo a extremo y Google no los cuenta como recogidos. Aun así quedan marcados esos tipos por el chat de los directos, que no lleva ese cifrado.
- **Podcasts:** se quedan en el móvil hasta que la persona los publica o los comparte.

## 3. Otras declaraciones

### Acceso a la aplicación

Elige que **toda la funcionalidad está disponible sin acceso especial** y, si permite añadir instrucciones, pega:

```
No login is required. To test:
1. Open the app and accept the terms.
2. Tap "Iniciar transmisión" and allow camera and microphone. Share the link and open it in any browser to watch the live stream and use the chat.
3. Friends, calls and messages need two devices: on both, tap "Amigos", enter a name, and add the other one with its QR code or link. Tap the friend to call, or the chat icon to send a message.
4. Report or block: long-press a friend, or tap a chat message, and choose "Denunciar o bloquear".
5. Delete data: scroll to the bottom of the main screen, tap "Privacidad y seguridad", then "Borrar mis datos".
```

### Servicios en primer plano

Cada tipo pide un texto y un **vídeo** donde se vea cómo lo activa la persona. Puedes subirlos a YouTube como *No listado*.

| Tipo | Texto | Qué grabar |
|---|---|---|
| **Cámara** | La persona inicia una emisión en directo y puede salir de la app sin que se corte. Una notificación permanente lo indica y permite detenerla. Si se interrumpe, quienes la ven pierden la imagen. | Iniciar, salir al escritorio, enseñar la notificación y detener desde ella |
| **Micrófono** | La persona inicia una emisión, una llamada o la grabación de un podcast, que sigue con la pantalla bloqueada. Una notificación lo indica. Si se interrumpe, se pierde el sonido o parte de la grabación. | Grabar un podcast, bloquear la pantalla, desbloquear y parar |
| **Proyección de contenido multimedia** | La persona elige compartir su pantalla en una emisión o llamada y acepta el aviso de Android. Tiene que seguir mientras usa otras apps, porque es lo que está enseñando. | Tocar 🖥️, aceptar, abrir otra app y dejar de compartir |
| **Sincronización de datos** | La persona publica un episodio de podcast en su cuenta de Spreaker. La subida puede durar minutos y continúa si sale de la app. Si se interrumpe, el episodio no se publica. | Tocar publicar, salir de la app y enseñar la notificación de la subida |

### Intent de pantalla completa

Uso principal: **llamadas**. Texto:

```
QuickStream permite llamar a otras personas. Cuando un amigo te llama, se muestra la pantalla de llamada entrante con los botones Aceptar y Rechazar, también con el móvil bloqueado. No se usa para nada más.
```

### Clasificación de contenido

- Categoría: la de comunicación o redes sociales.
- ¿Los usuarios interactúan o intercambian contenido? **Sí** (voz, vídeo, texto, imágenes y audio).
- ¿Se puede bloquear? **Sí**. ¿Se puede denunciar? **Sí**. ¿Se modera el chat? Se revisan las denuncias; no hay moderación previa.
- ¿Comparte la ubicación? **No**. ¿Compras digitales? **No**.
- Violencia, sexo, lenguaje soez, drogas o apuestas como contenido propio de la app: **No**.

### Resto

| Declaración | Respuesta |
|---|---|
| Público objetivo | **Solo 18 años o más** |
| Anuncios | **No** |
| ID de publicidad | **No** lo usa |
| App de noticias, salud, finanzas o de organismos públicos | **No** |

## 4. Solicitud de acceso a producción

Después de los 14 días de prueba, Google pregunta cómo ha ido. Apunta durante la prueba:

- Cómo encontraste a las personas y qué les pediste probar.
- Qué usaron: emitir, llamar, mensajes, podcast.
- Qué problemas contaron y qué versión los arregló.
