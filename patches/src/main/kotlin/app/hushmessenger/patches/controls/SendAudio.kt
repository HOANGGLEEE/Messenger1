package app.hushmessenger.patches.controls

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.StringReference

/**
 * An audio file sent with File in a chat's + menu goes out as a voice message. A chat has one of two composers, and each
 * sends a picked file its own way. The older one makes the file a media item whose type decides what goes out, AUDIO the
 * voice message bubble and FILE a file to download, so its picked-file handler asks the extension what type the file goes
 * as. The newer one, which end-to-end encrypted chats use, hands the copied file to a sender that wraps it in a file
 * message and sends that. Its voice recorder sends a voice message the same way, with the clip's address and length, and
 * Messenger uploads that as MP3 audio, so the sender asks the extension how long the file runs and, for a file the voice
 * player plays, sends the voice message instead. File's own picker only offers documents, so each place that opens one
 * asks the extension for the types it offers, which adds audio.
 */
internal const val SEND_AUDIO = "send_audio"

/** Only the older composer's picked-file handler says this. */
private const val FILE_HANDLER_ERROR = "Error renaming file in FilePickerSelectionHandler.kt"
private const val SEND_EVENT = "Lcom/facebook/xapp/messaging/composer/send/event/SendMessageEvent;"
private const val WAVEFORM = "Lcom/facebook/xapp/messaging/threadview/model/audio/WaveformData;"
private const val FROM_FILE = "Landroid/net/Uri;->fromFile(Ljava/io/File;)Landroid/net/Uri;"
private const val JAVA_FILE = "Ljava/io/File;"
private const val URI = "Landroid/net/Uri;"
private const val STRING = "Ljava/lang/String;"
private const val SEND = "Lapp/hushmessenger/extension/SendAudio;"
internal const val SEND_AUDIO_FILE_TYPE_CALL = "$SEND->fileType(Ljava/lang/Enum;Landroid/net/Uri;)Ljava/lang/Enum;"
internal const val SEND_AUDIO_LENGTH_CALL = "$SEND->voiceLength(Ljava/io/File;)J"
internal const val SEND_AUDIO_PICKER_CALL = "$SEND->pickerTypes([Ljava/lang/String;)[Ljava/lang/String;"
private const val SET_TYPE = "Landroid/content/Intent;->setType(Ljava/lang/String;)Landroid/content/Intent;"
private const val PUT_TYPES = "Landroid/content/Intent;->putExtra(Ljava/lang/String;[Ljava/lang/String;)Landroid/content/Intent;"

/** Types in every list of documents File's pickers offer, each kept on the class that opens the picker. */
private val DOCUMENT_TYPES = listOf("application/pdf", "application/msword",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document")

/**
 * Where each hook goes, read at discovery: the older composer's picked-file handler with the media type field it sets
 * and that type's enum, and the newer composer's file sender with its file message, the base that message shares with
 * the others, the voice message it sends instead, and the methods that open File's pickers.
 */
internal data class SendAudioRoute(val handler: String, val typeField: String, val typeEnum: String, val sender: String,
    val fileMessage: String, val messageBase: String, val voice: VoiceMessage, val pickers: Set<String>)

/** The newer composer's voice message: its class, and its length and address fields. */
internal data class VoiceMessage(val type: String, val length: String, val uri: String)

/** The texts and address a file message holds, by type, sorted. */
private val FILE_MESSAGE_FIELDS = listOf(URI, STRING, STRING).sorted()

/** Set by [findSendAudio] and cleared once the controls are in. */
internal var sendAudioRoute: SendAudioRoute? = null

private fun sendAudioChanged(detail: String): Nothing =
    throw PatchException("Messenger controls: sending a picked file changed ($detail)")

private fun Instruction.sendString() = ((this as? ReferenceInstruction)?.reference as? StringReference)?.string
private fun Method.sendStrings() = implementation?.instructions?.mapNotNull { it.sendString() }?.toSet().orEmpty()
private fun ClassDef.instanceFieldTypes() = fields.filter { !AccessFlags.STATIC.isSet(it.accessFlags) }.map { it.type }.sorted()

/** Messenger's media type enum: the one whose constants include AUDIO and FILE. */
private fun ClassDef.isMediaType(): Boolean = superclass == "Ljava/lang/Enum;" &&
    methods.singleOrNull { it.name == "<clinit>" }?.sendStrings()?.containsAll(listOf("AUDIO", "FILE")) == true

/** Where the picked-file handler sets the file's media type, and the registers around it. */
internal data class AudioTypeSite(val at: Int, val type: Int, val builder: Int, val uri: Int, val field: String, val enum: String)

/**
 * The handler's one store of a media type constant into the builder it makes the picked file with, right after it loads
 * the constant, with the file's address stored into the same builder a few lines before and still in its register.
 * [isEnum] says whether a type is Messenger's media type enum.
 */
internal fun Method.audioTypeSite(isEnum: (String) -> Boolean): AudioTypeSite? {
    val code = implementation?.instructions?.toList() ?: return null
    if (FILE_HANDLER_ERROR !in sendStrings()) return null
    val landings = jumpTargets()
    val sites = code.indices.mapNotNull { i ->
        val put = code[i]
        if (put.opcode != Opcode.IPUT_OBJECT || i < 2) return@mapNotNull null
        val field = put.galleryField() ?: return@mapNotNull null
        if (!isEnum(field.type)) return@mapNotNull null
        val type = (put as TwoRegisterInstruction).registerA
        val builder = put.registerB
        val load = code[i - 1]
        if (load.opcode != Opcode.SGET_OBJECT || (load as OneRegisterInstruction).registerA != type ||
            load.galleryField()?.definingClass != field.type) return@mapNotNull null
        val stored = (i - 2 downTo maxOf(0, i - 8)).firstOrNull { j ->
            val earlier = code[j]
            earlier.opcode == Opcode.IPUT_OBJECT && (earlier as TwoRegisterInstruction).registerB == builder &&
                earlier.galleryField()?.let { it.type == URI && it.definingClass == field.definingClass } == true
        } ?: return@mapNotNull null
        val uri = (code[stored] as TwoRegisterInstruction).registerA
        // Straight from the address to the type, nothing landing in between, and the address untouched on the way.
        if ((stored + 1..i + 1).any { it in landings } || (stored + 1 until i).any { code[it].galleryWrites(uri) }) return@mapNotNull null
        if (maxOf(type, builder, uri) > 15 || code.galleryReach(i + 1) == null || !code.galleryFree(i + 1, type)) return@mapNotNull null
        AudioTypeSite(i, type, builder, uri, field.toString(), field.type)
    }
    return sites.singleOrNull()
}

/**
 * How the newer composer's file sender sends: the register its copied file comes in, the parameters it copies onto the
 * message, the label and call that make the send event, and the call and parameter that send it.
 */
internal data class FileSendSite(val file: Int, val stores: List<Pair<Int, String>>, val label: String, val event: String,
    val composer: Int, val dispatch: String, val message: String, val base: String)

/**
 * The sender as 588 writes it, a static method whose first parameter is the copied file: it makes the file's address,
 * builds one file message, a message with an address and two texts, copies parameters onto the message's own fields,
 * makes the send event from it and a label, and sends that to the composer it was given, nothing after. Every register
 * the hook takes fits a short call, and it has three locals of its own that nothing jumps over. [specFields] gives a
 * class's superclass and its instance field types, sorted, and [isFile] says whether a type is a file.
 */
internal fun Method.fileSendSite(isFile: (String) -> Boolean, specFields: (String) -> Pair<String, List<String>>?): FileSendSite? {
    val code = implementation?.instructions?.toList() ?: return null
    if (!AccessFlags.STATIC.isSet(accessFlags) || returnType != "V" || parameterTypes.isEmpty() || !isFile(parameterTypes[0].toString())) return null
    val parameters = parameterTypes.size
    if (parameterTypes.any { "$it" == "J" || "$it" == "D" } || implementation!!.registerCount - parameters < 3 || 0 in jumpTargets()) return null
    val first = parameterRegister(0)
    if (code.count { it.galleryMethod()?.toString() == FROM_FILE } != 1) return null
    val made = code.indices.filter { code[it].opcode == Opcode.NEW_INSTANCE }
        .filter { specFields(code[it].galleryType().orEmpty())?.second == FILE_MESSAGE_FIELDS }
    val at = made.singleOrNull() ?: return null
    val spec = (code[at] as OneRegisterInstruction).registerA
    val message = code[at].galleryType()!!
    val base = specFields(message)!!.first
    val events = code.indices.filter { i ->
        val call = code[i].galleryMethod()
        code[i].opcode == Opcode.INVOKE_STATIC && call?.definingClass == SEND_EVENT && call.returnType == SEND_EVENT &&
            call.parameterTypes.map { it.toString() } == listOf(base, STRING)
    }
    val send = events.singleOrNull() ?: return null
    val (event, label) = (code[send] as FiveRegisterInstruction).let { it.registerC to it.registerD }
    if (event != spec || send + 3 >= code.size) return null
    val labelAt = (send - 1 downTo 0).firstOrNull { code[it].galleryWrites(label) } ?: return null
    val text = code[labelAt].takeIf { it.opcode == Opcode.CONST_STRING }?.sendString() ?: return null
    val result = code[send + 1]
    val dispatch = code[send + 2]
    if (result.opcode != Opcode.MOVE_RESULT_OBJECT || dispatch.opcode != Opcode.INVOKE_STATIC || code[send + 3].opcode != Opcode.RETURN_VOID) return null
    val sent = (result as OneRegisterInstruction).registerA
    val (composer, argument) = (dispatch as FiveRegisterInstruction).let {
        if (it.registerCount != 2) return null
        it.registerC to it.registerD
    }
    if (argument != sent || dispatch.galleryMethod()?.returnType != "V" || composer !in first until first + parameters) return null
    if ((0 until send + 2).any { code[it].galleryWrites(composer) }) return null
    // The message's own fields, each set from a parameter nothing changed on the way.
    val stores = code.indices.filter { i ->
        code[i].opcode == Opcode.IPUT_OBJECT && (code[i] as TwoRegisterInstruction).registerB == spec && code[i].galleryField()?.definingClass == base
    }.map { i ->
        val from = (code[i] as TwoRegisterInstruction).registerA
        if (from !in first until first + parameters || (0 until i).any { code[it].galleryWrites(from) }) return null
        from to code[i].galleryField().toString()
    }
    if ((listOf(first, composer) + stores.map { it.first }).any { it > 15 }) return null
    return FileSendSite(first, stores, text, code[send].galleryMethod().toString(), composer, dispatch.galleryMethod().toString(), message, base)
}

/** Where a picker's intent is handed the types it offers, and the register that list is in. */
internal data class PickerTypesSite(val at: Int, val types: Int)

/** The one hand-off of a list of types to the picker intent a method makes, with nothing jumping straight to it. */
internal fun Method.pickerTypesSite(): PickerTypesSite? {
    val code = implementation?.instructions?.toList() ?: return null
    val at = code.indices.filter { code[it].opcode == Opcode.INVOKE_VIRTUAL && code[it].galleryMethod()?.toString() == PUT_TYPES }
        .singleOrNull() ?: return null
    if (code.none { it.galleryMethod()?.toString() == SET_TYPE } || at in jumpTargets()) return null
    return PickerTypesSite(at, (code[at] as FiveRegisterInstruction).registerE)
}

/** The methods that open File's pickers: each on a class that keeps a list of document types. */
private fun documentPickers(all: List<ClassDef>): List<Method> = all.filter { cls ->
    cls.methods.singleOrNull { it.name == "<clinit>" }?.sendStrings()?.containsAll(DOCUMENT_TYPES) == true
}.flatMap { cls -> cls.methods.filter { it.pickerTypesSite() != null } }

/** The voice message beside the file message: the one other message with a length, an address, a waveform and a flag. */
private fun voiceMessage(all: List<ClassDef>, base: String): VoiceMessage? {
    val voices = all.filter { cls ->
        cls.superclass == base && cls.instanceFieldTypes() == listOf("J", URI, "Z", WAVEFORM).sorted() &&
            cls.methods.any { it.name == "<init>" && it.parameterTypes.isEmpty() && !AccessFlags.STATIC.isSet(it.accessFlags) }
    }
    val voice = voices.singleOrNull() ?: return null
    val fields = voice.fields.filter { !AccessFlags.STATIC.isSet(it.accessFlags) }
    val field = { type: String -> fields.single { it.type == type }.let { "${voice.type}->${it.name}:${it.type}" } }
    return VoiceMessage(voice.type, field("J"), field(URI))
}

/**
 * The older composer's picked-file handler, the newer one's file sender, and the methods that open File's pickers, or
 * none. The handler is the one method that says its own error, and the sender the one method shaped like
 * [fileSendSite]. Without a picker that offers audio there's nothing to send, so one has to be there too. Each hook's registers are checked here
 * too, so a changed build finds nothing instead of a hook that can't go in.
 */
internal fun findSendAudio(classes: Iterable<ClassDef>): List<Method> {
    sendAudioRoute = null
    val all = classes.toList()
    val byType = all.associateBy { it.type }
    val isEnum = { type: String -> byType[type]?.isMediaType() == true }
    val handler = all.flatMap { cls -> cls.methods.filter { FILE_HANDLER_ERROR in it.sendStrings() } }.singleOrNull() ?: return emptyList()
    val site = handler.audioTypeSite(isEnum) ?: return emptyList()
    val isFile = { type: String -> type == JAVA_FILE || byType[type]?.superclass == JAVA_FILE }
    val specFields = { type: String -> byType[type]?.let { cls -> cls.superclass.orEmpty() to cls.instanceFieldTypes() } }
    val senders = all.flatMap { cls -> cls.methods.filter { it.fileSendSite(isFile, specFields) != null } }
    val sender = senders.singleOrNull() ?: return emptyList()
    val send = sender.fileSendSite(isFile, specFields)!!
    val voice = voiceMessage(all, send.base) ?: return emptyList()
    val pickers = documentPickers(all)
    if (pickers.isEmpty()) return emptyList()
    sendAudioRoute = SendAudioRoute(handler.hookId(), site.field, site.enum, sender.hookId(), send.message, send.base, voice,
        pickers.map { it.hookId() }.toSet())
    return listOf(handler, sender) + pickers
}

/**
 * The sender's shape, read again on the method being changed. The file and message classes were read at discovery, so
 * here the file message is the one class known to be one, and the copied file's class is taken as a file's.
 */
private fun MutableMethod.senderSite(route: SendAudioRoute): FileSendSite? =
    fileSendSite({ true }) { type -> if (type == route.fileMessage) route.messageBase to FILE_MESSAGE_FIELDS else null }

/** Checks a hook's stock shape before anything is changed, and refuses a shape it doesn't know. */
internal fun MutableMethod.validateSendAudio() {
    val route = sendAudioRoute ?: sendAudioChanged("no route")
    when (hookId()) {
        route.handler -> {
            val site = audioTypeSite { it == route.typeEnum } ?: sendAudioChanged("where the picked file's type is set")
            if (site.field != route.typeField) sendAudioChanged("the picked file's type field")
        }
        route.sender -> if (senderSite(route) == null) sendAudioChanged("how the encrypted chat's composer sends a file")
        in route.pickers -> if (pickerTypesSite() == null) sendAudioChanged("the types File's picker offers")
        else -> throw PatchException("Messenger controls: unexpected send_audio hook ${hookId()}")
    }
}

/**
 * The older composer's handler asks what type the picked file goes as. The newer one's sender asks first how long the
 * file runs as a voice message, and for one that runs sends the voice message the way the recorder does, with the file's
 * address and length and the sender's own fields, label and composer; anything else goes on to the file message. With
 * the switch off each call hands back what it was given, or no length. A picker's types go through the extension on
 * their way to its intent.
 */
internal fun MutableMethod.injectSendAudio() {
    validateSendAudio()
    val route = sendAudioRoute!!
    when (hookId()) {
        route.handler -> {
            val site = audioTypeSite { it == route.typeEnum }!!
            addInstructions(site.at + 1, """
                invoke-static {v${site.type}, v${site.uri}}, $SEND_AUDIO_FILE_TYPE_CALL
                move-result-object v${site.type}
                check-cast v${site.type}, ${site.enum}
                iput-object v${site.type}, v${site.builder}, ${site.field}
            """.trimIndent())
        }
        route.sender -> {
            val site = senderSite(route)!!
            val voice = route.voice
            val stores = site.stores.joinToString("\n") { (from, field) -> "iput-object v$from, v2, $field" }
            addInstructionsWithLabels(0, """
                invoke-static {v${site.file}}, $SEND_AUDIO_LENGTH_CALL
                move-result-wide v0
                long-to-int v2, v0
                if-ltz v2, :stock_file
                new-instance v2, ${voice.type}
                invoke-direct {v2}, ${voice.type}-><init>()V
                iput-wide v0, v2, ${voice.length}
                invoke-static {v${site.file}}, $FROM_FILE
                move-result-object v0
                iput-object v0, v2, ${voice.uri}
                $stores
                const-string v0, "${site.label}"
                invoke-static {v2, v0}, ${site.event}
                move-result-object v0
                invoke-static {v${site.composer}, v0}, ${site.dispatch}
                return-void
            """.trimIndent(), ExternalLabel("stock_file", getInstruction(0)))
        }
        in route.pickers -> {
            val site = pickerTypesSite()!!
            addInstructions(site.at, """
                invoke-static/range {v${site.types} .. v${site.types}}, $SEND_AUDIO_PICKER_CALL
                move-result-object v${site.types}
            """.trimIndent())
        }
    }
}
