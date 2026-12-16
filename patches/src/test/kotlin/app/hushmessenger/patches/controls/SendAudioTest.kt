package app.hushmessenger.patches.controls

import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.immutable.ImmutableField
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private const val HANDLER = "LX/SaH;"
private const val BUILDER = "LX/SaB;"
private const val MEDIA_TYPE = "LX/SaT;"
private const val SENDER = "LX/SaW;"
private const val COPIED_FILE = "LX/SaF;"
private const val COMPOSER = "LX/SaJ;"
private const val MESSAGE = "LX/SaS;"
private const val FILE_MESSAGE = "LX/SaM;"
private const val VOICE_MESSAGE = "LX/SaV;"
private const val MEDIA = "Lcom/facebook/ui/media/attachments/model/MediaResource;"
private const val EVENT = "Lcom/facebook/xapp/messaging/composer/send/event/SendMessageEvent;"
private const val WAVEFORM_DATA = "Lcom/facebook/xapp/messaging/threadview/model/audio/WaveformData;"
private const val EVENT_CALL = "$EVENT->A01($MESSAGE${"Ljava/lang/String;"})$EVENT"
private const val DISPATCH_CALL = "LX/SaA;->A03(${COMPOSER}Lcom/facebook/xapp/messaging/composer/event/ComposerEvent;)V"
internal const val SYNTHETIC_SEND_AUDIO_HANDLER = "$HANDLER->call()Ljava/lang/Object;"
internal const val SYNTHETIC_SEND_AUDIO_SENDER = "$SENDER->A04($COPIED_FILE$MEDIA${COMPOSER}Ljava/lang/String;Ljava/lang/String;)V"
private const val ENTRY_PICKER = "LX/SaP;"
private const val LIST_PICKER = "LX/SaQ;"
private const val OWN_PICKER = "LX/SaR;"
internal const val SYNTHETIC_SEND_AUDIO_ENTRY_PICKER = "$ENTRY_PICKER->A00(${COMPOSER}$ENTRY_PICKER)V"
internal const val SYNTHETIC_SEND_AUDIO_LIST_PICKER = "$LIST_PICKER->A00([Ljava/lang/String;)Landroid/content/Intent;"
internal const val SYNTHETIC_SEND_AUDIO_OWN_PICKER = "$OWN_PICKER->A00()Z"
private val PICKERS = setOf(SYNTHETIC_SEND_AUDIO_ENTRY_PICKER, SYNTHETIC_SEND_AUDIO_LIST_PICKER, SYNTHETIC_SEND_AUDIO_OWN_PICKER)
internal val SYNTHETIC_SEND_AUDIO = setOf(SYNTHETIC_SEND_AUDIO_HANDLER, SYNTHETIC_SEND_AUDIO_SENDER) + PICKERS
private const val PUT_TYPES_CALL = "Landroid/content/Intent;->putExtra(Ljava/lang/String;[Ljava/lang/String;)Landroid/content/Intent;"
private const val TYPE_FIELD = "$BUILDER->A0R:$MEDIA_TYPE"
private const val URI_FIELD = "$BUILDER->A0H:Landroid/net/Uri;"
private const val VOICE_INIT = "$VOICE_MESSAGE-><init>()V"

/** The picked-file handler as 588 writes it: the copied file's address, then FILE as its type, then the rest. */
private fun handlerBody(between: String = "") = """
    iget-object v3, p0, $HANDLER->A00:Landroid/net/Uri;
    if-eqz v3, :fail
    invoke-static {}, $BUILDER->A00()$BUILDER
    move-result-object v2
    iput-object v3, v2, $URI_FIELD
    $between
    sget-object v0, $MEDIA_TYPE->A01:$MEDIA_TYPE
    iput-object v0, v2, $TYPE_FIELD
    const-string v0, "audio/mpeg"
    iput-object v0, v2, $BUILDER->A0w:Ljava/lang/String;
    return-object v2
    :fail
    const-string v0, "Error renaming file in FilePickerSelectionHandler.kt"
    new-instance v1, Ljava/io/IOException;
    invoke-direct {v1, v0}, Ljava/io/IOException;-><init>(Ljava/lang/String;)V
    throw v1
""".trimIndent()

/**
 * The encrypted chats' file sender as 588 writes it, p0 to p4 in v3 to v7 at eight registers: the copied file's address
 * and name into a file message, two parameters onto the message's own fields, then the send event made and sent to the
 * composer.
 */
private fun senderBody(before: String = "", copied: String = "p4", after: String = "") = """
    $before
    invoke-static {p0}, Landroid/net/Uri;->fromFile(Ljava/io/File;)Landroid/net/Uri;
    move-result-object v2
    new-instance v1, $FILE_MESSAGE
    invoke-direct {v1}, $FILE_MESSAGE-><init>()V
    iput-object v2, v1, $FILE_MESSAGE->A00:Landroid/net/Uri;
    invoke-virtual {p0}, Ljava/io/File;->getName()Ljava/lang/String;
    move-result-object v0
    iput-object v0, v1, $FILE_MESSAGE->A02:Ljava/lang/String;
    iput-object $copied, v1, $MESSAGE->A0A:Ljava/lang/String;
    iput-object p3, v1, $MESSAGE->A09:Ljava/lang/String;
    const-string v0, "unknown"
    invoke-static {v1, v0}, $EVENT_CALL
    move-result-object v0
    invoke-static {p2, v0}, $DISPATCH_CALL
    $after
    return-void
""".trimIndent()

private fun field(owner: String, name: String, type: String) = ImmutableField(owner, name, type, AccessFlags.PUBLIC.value, null, null, null)

private fun mediaTypeClass(constants: List<String> = listOf("AUDIO", "FILE")) = fixtureClass(MEDIA_TYPE, listOf(
    fixtureMethod("$MEDIA_TYPE-><clinit>()V", constants.joinToString("\n") { "const-string v0, \"$it\"" } + "\nreturn-void",
        registers = 1, flags = AccessFlags.STATIC.value or AccessFlags.CONSTRUCTOR.value),
), superclass = "Ljava/lang/Enum;")

private fun handlerClass(body: String = handlerBody()) = fixtureClass(HANDLER, listOf(
    fixtureMethod(SYNTHETIC_SEND_AUDIO_HANDLER, body, registers = 9),
), interfaces = listOf("Ljava/util/concurrent/Callable;"))

private fun senderClass(body: String = senderBody(), registers: Int = 8) = fixtureClass(SENDER, listOf(
    fixtureMethod(SYNTHETIC_SEND_AUDIO_SENDER, body, registers = registers, flags = AccessFlags.PUBLIC.value or AccessFlags.STATIC.value),
))

private fun copiedFileClass(superclass: String = "Ljava/io/File;") = fixtureClass(COPIED_FILE, superclass = superclass)

private fun fileMessageClass() = fixtureClass(FILE_MESSAGE, superclass = MESSAGE, extraFields = listOf(
    field(FILE_MESSAGE, "A00", "Landroid/net/Uri;"), field(FILE_MESSAGE, "A01", "Ljava/lang/String;"),
    field(FILE_MESSAGE, "A02", "Ljava/lang/String;"),
))

private fun voiceMessageClass(type: String = VOICE_MESSAGE) = fixtureClass(type, listOf(
    fixtureMethod("$type-><init>()V", "return-void", registers = 1, flags = AccessFlags.PUBLIC.value or AccessFlags.CONSTRUCTOR.value),
), superclass = MESSAGE, extraFields = listOf(
    field(type, "A00", "J"), field(type, "A01", "Landroid/net/Uri;"), field(type, "A02", WAVEFORM_DATA), field(type, "A03", "Z"),
))

/** The document types a picker's class keeps, as its static initializer lists them. */
private val DOCUMENTS = listOf("application/pdf", "application/msword",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document")

private fun documentTypes(owner: String, types: List<String> = DOCUMENTS) = fixtureMethod("$owner-><clinit>()V",
    types.joinToString("\n") { "const-string v0, \"$it\"" } + "\nreturn-void",
    registers = 1, flags = AccessFlags.STATIC.value or AccessFlags.CONSTRUCTOR.value)

private const val ANY_TYPE = """const-string v0, "*/*"
    invoke-virtual {v1, v0}, Landroid/content/Intent;->setType(Ljava/lang/String;)Landroid/content/Intent;"""

/** The older composer's picker: the list, with the text types added when the server says so, where the branch lands. */
private fun entryPicker(types: List<String> = DOCUMENTS, last: String = "") = fixtureClass(ENTRY_PICKER, listOf(documentTypes(ENTRY_PICKER, types),
    fixtureMethod(SYNTHETIC_SEND_AUDIO_ENTRY_PICKER, """
        new-instance v1, Landroid/content/Intent;
        $ANY_TYPE
        sget-object v2, $ENTRY_PICKER->A06:[Ljava/lang/String;
        if-eqz v0, :offer
        sget-object v2, $ENTRY_PICKER->A05:[Ljava/lang/String;
        :offer
        const-string v0, "android.intent.extra.MIME_TYPES"
        $last
        invoke-virtual {v1, v0, v2}, $PUT_TYPES_CALL
        return-void
    """.trimIndent(), registers = 5, flags = AccessFlags.PUBLIC.value or AccessFlags.STATIC.value)))

/** The newer composer's picker, handed its list, with no local left once the intent and a text are in. */
private fun listPicker() = fixtureClass(LIST_PICKER, listOf(documentTypes(LIST_PICKER),
    fixtureMethod(SYNTHETIC_SEND_AUDIO_LIST_PICKER, """
        new-instance v1, Landroid/content/Intent;
        $ANY_TYPE
        const-string v0, "android.intent.extra.MIME_TYPES"
        invoke-virtual {v1, v0, p0}, $PUT_TYPES_CALL
        return-object v1
    """.trimIndent(), registers = 3, flags = AccessFlags.PUBLIC.value or AccessFlags.STATIC.value)))

/** The newer composer's other picker, which reads its own list. */
private fun ownPicker() = fixtureClass(OWN_PICKER, listOf(documentTypes(OWN_PICKER),
    fixtureMethod(SYNTHETIC_SEND_AUDIO_OWN_PICKER, """
        new-instance v1, Landroid/content/Intent;
        $ANY_TYPE
        const-string v2, "android.intent.extra.MIME_TYPES"
        sget-object v0, $OWN_PICKER->A02:[Ljava/lang/String;
        invoke-virtual {v1, v2, v0}, $PUT_TYPES_CALL
        const/4 v0, 0x1
        return v0
    """.trimIndent(), registers = 4)))

/**
 * Both composers' file routes as the stock build has them: the handler and its media type, the sender and its messages,
 * and the three pickers File opens.
 */
internal fun sendAudioFixture(vararg replace: MutableClass): List<MutableClass> {
    val classes = listOf(mediaTypeClass(), handlerClass(), senderClass(), copiedFileClass(), fixtureClass(MESSAGE), fileMessageClass(),
        voiceMessageClass(), entryPicker(), listPicker(), ownPicker())
    return classes.filter { cls -> replace.none { it.type == cls.type } } + replace
}

private fun Method.code() = implementation!!.instructions.toList()

private fun Method.reference(at: Int) = (code()[at] as ReferenceInstruction).reference.toString()

private fun List<MutableClass>.method(id: String) = MutableMethod(flatMap { it.methods }.single { it.hookId() == id })

class SendAudioTest {
    @AfterTest fun reset() {
        activeProfile = SYNTHETIC_PROFILE
        sendAudioRoute = null
    }

    private fun found(classes: List<ClassDef>) = mirroredControls(classes).getValue(SEND_AUDIO)

    @Test fun theFinderAndItsMirrorTakeTheStockHooks() {
        val found = found(sendAudioFixture())
        assertEquals(SYNTHETIC_SEND_AUDIO, found.map { it.hookId() }.toSet())
        validateControls(mapOf(SEND_AUDIO to found), setOf(SEND_AUDIO))
        assertEquals(SendAudioRoute(SYNTHETIC_SEND_AUDIO_HANDLER, TYPE_FIELD, MEDIA_TYPE, SYNTHETIC_SEND_AUDIO_SENDER, FILE_MESSAGE, MESSAGE,
            VoiceMessage(VOICE_MESSAGE, "$VOICE_MESSAGE->A00:J", "$VOICE_MESSAGE->A01:Landroid/net/Uri;"), PICKERS), sendAudioRoute)
    }

    @Test fun aChangedRouteIsFoundAsNoRouteAtAll() {
        val cases = mapOf(
            "no picked-file handler" to sendAudioFixture().filter { it.type != HANDLER },
            "the handler's address is overwritten before the type" to sendAudioFixture(handlerClass(handlerBody("const/4 v3, 0x0"))),
            "the type isn't Messenger's media type" to sendAudioFixture(mediaTypeClass(listOf("PHOTO", "VIDEO"))),
            "no file sender" to sendAudioFixture().filter { it.type != SENDER },
            "the sender isn't handed a file" to sendAudioFixture(copiedFileClass(superclass = "Ljava/lang/Object;")),
            "no voice message" to sendAudioFixture().filter { it.type != VOICE_MESSAGE },
            "a second voice message" to sendAudioFixture() + voiceMessageClass("LX/SaU;"),
            "no locals for the hook" to sendAudioFixture(senderClass(registers = 7)),
            "something runs after the send" to sendAudioFixture(senderClass(senderBody(after = "const/4 v0, 0x0"))),
            "the composer changes before the send" to sendAudioFixture(senderClass(senderBody(before = "move-object p2, p1"))),
            "no picker for files" to sendAudioFixture().filter { it.type !in setOf(ENTRY_PICKER, LIST_PICKER, OWN_PICKER) },
            "a copied field isn't a parameter's" to sendAudioFixture(senderClass(senderBody(copied = "v0"))),
        )
        for ((case, classes) in cases) {
            assertTrue(found(classes).isEmpty(), case)
            assertEquals(null, sendAudioRoute, case)
            assertFailsWith<PatchException>(case) { validateControls(mirroredControls(classes), setOf(SEND_AUDIO)) }
        }
    }

    @Test fun theHandlerAsksWhatTypeThePickedFileGoesAs() {
        val classes = sendAudioFixture()
        findSendAudio(classes)
        val method = classes.method(SYNTHETIC_SEND_AUDIO_HANDLER)
        val before = method.code()
        injectControl(SEND_AUDIO, mapOf(SEND_AUDIO to listOf(method)))
        val code = method.code()
        assertEquals(before.size + 4, code.size)
        val at = code.indexOfFirst { (it as? ReferenceInstruction)?.reference?.toString() == SEND_AUDIO_FILE_TYPE_CALL }
        assertEquals(TYPE_FIELD, method.reference(at - 1))
        assertEquals(listOf(0, 3), (code[at] as FiveRegisterInstruction).let { listOf(it.registerC, it.registerD) })
        assertEquals(Opcode.MOVE_RESULT_OBJECT, code[at + 1].opcode)
        assertEquals(MEDIA_TYPE, method.reference(at + 2))
        assertEquals(TYPE_FIELD, method.reference(at + 3))
        assertEquals(listOf(0, 2), (code[at + 3] as TwoRegisterInstruction).let { listOf(it.registerA, it.registerB) })
        // The failure branch still lands on its own message.
        val fail = code.indexOfFirst { it.opcode == Opcode.IF_EQZ }
        assertEquals("Error renaming file in FilePickerSelectionHandler.kt", method.reference(code.branchTarget(fail)))
    }

    @Test fun theSenderSendsAVoiceMessageForAFileThatRunsAndTheFileMessageOtherwise() {
        val classes = sendAudioFixture()
        findSendAudio(classes)
        val method = classes.method(SYNTHETIC_SEND_AUDIO_SENDER)
        val before = method.code()
        injectControl(SEND_AUDIO, mapOf(SEND_AUDIO to listOf(method)))
        val code = method.code()
        val added = 17
        assertEquals(before, code.drop(added))
        assertEquals(SEND_AUDIO_LENGTH_CALL, method.reference(0))
        assertEquals(3, (code[0] as FiveRegisterInstruction).registerC)
        assertEquals(Opcode.MOVE_RESULT_WIDE, code[1].opcode)
        assertEquals(0, (code[1] as OneRegisterInstruction).registerA)
        assertEquals(Opcode.LONG_TO_INT, code[2].opcode)
        assertEquals(listOf(2, 0), (code[2] as TwoRegisterInstruction).let { listOf(it.registerA, it.registerB) })
        // No length: straight on to the stock file message.
        assertEquals(Opcode.IF_LTZ, code[3].opcode)
        assertEquals(added, code.branchTarget(3))
        assertEquals(VOICE_MESSAGE, method.reference(4))
        assertEquals(VOICE_INIT, method.reference(5))
        assertEquals(Opcode.IPUT_WIDE, code[6].opcode)
        assertEquals("$VOICE_MESSAGE->A00:J", method.reference(6))
        assertEquals(listOf(0, 2), (code[6] as TwoRegisterInstruction).let { listOf(it.registerA, it.registerB) })
        assertEquals("Landroid/net/Uri;->fromFile(Ljava/io/File;)Landroid/net/Uri;", method.reference(7))
        assertEquals(3, (code[7] as FiveRegisterInstruction).registerC)
        assertEquals("$VOICE_MESSAGE->A01:Landroid/net/Uri;", method.reference(9))
        // The sender's own fields, from the same parameters the file message takes them from.
        assertEquals("$MESSAGE->A0A:Ljava/lang/String;", method.reference(10))
        assertEquals(listOf(7, 2), (code[10] as TwoRegisterInstruction).let { listOf(it.registerA, it.registerB) })
        assertEquals("$MESSAGE->A09:Ljava/lang/String;", method.reference(11))
        assertEquals(listOf(6, 2), (code[11] as TwoRegisterInstruction).let { listOf(it.registerA, it.registerB) })
        assertEquals("unknown", method.reference(12))
        assertEquals(EVENT_CALL, method.reference(13))
        assertEquals(listOf(2, 0), (code[13] as FiveRegisterInstruction).let { listOf(it.registerC, it.registerD) })
        assertEquals(Opcode.MOVE_RESULT_OBJECT, code[14].opcode)
        assertEquals(DISPATCH_CALL, method.reference(15))
        assertEquals(listOf(5, 0), (code[15] as FiveRegisterInstruction).let { listOf(it.registerC, it.registerD) })
        assertEquals(Opcode.RETURN_VOID, code[16].opcode)
    }

    @Test fun onlyAPickerOfDocumentsThatHandsItsIntentOneListIsHooked() {
        val others = SYNTHETIC_SEND_AUDIO - SYNTHETIC_SEND_AUDIO_ENTRY_PICKER
        val put = "invoke-virtual {v1, v0, v2}, $PUT_TYPES_CALL"
        val cases = mapOf(
            "a picker of something else" to entryPicker(types = listOf("image/png", "image/jpeg")),
            "two lists handed over" to entryPicker(last = put),
            "a branch to the hand-off" to entryPicker(last = "if-eqz v0, :put\nconst/4 v0, 0x0\n:put"),
        )
        for ((case, picker) in cases) {
            val found = found(sendAudioFixture(picker))
            assertEquals(others, found.map { it.hookId() }.toSet(), case)
            // A picker that moved fails the build's check instead of leaving audio out of it in silence.
            assertFailsWith<PatchException>(case) { validateControls(mapOf(SEND_AUDIO to found), setOf(SEND_AUDIO)) }
        }
    }

    @Test fun eachPickersTypesGoThroughTheExtensionOnTheirWayToItsIntent() {
        val classes = sendAudioFixture()
        findSendAudio(classes)
        for ((id, register) in mapOf(SYNTHETIC_SEND_AUDIO_ENTRY_PICKER to 2, SYNTHETIC_SEND_AUDIO_LIST_PICKER to 2, SYNTHETIC_SEND_AUDIO_OWN_PICKER to 0)) {
            val method = classes.method(id)
            val before = method.code()
            injectControl(SEND_AUDIO, mapOf(SEND_AUDIO to listOf(method)))
            val code = method.code()
            assertEquals(before.size + 2, code.size, id)
            val at = code.indexOfFirst { (it as? ReferenceInstruction)?.reference?.toString() == SEND_AUDIO_PICKER_CALL }
            val call = code[at] as RegisterRangeInstruction
            assertEquals(register to 1, call.startRegister to call.registerCount, id)
            assertEquals(Opcode.MOVE_RESULT_OBJECT, code[at + 1].opcode, id)
            assertEquals(register, (code[at + 1] as OneRegisterInstruction).registerA, id)
            assertEquals(PUT_TYPES_CALL, method.reference(at + 2), id)
            assertEquals(register, (code[at + 2] as FiveRegisterInstruction).registerE, id)
        }
    }

    @Test fun aMethodOffTheRouteRefusesTheSwitchBeforeAnyEdit() {
        val classes = sendAudioFixture()
        findSendAudio(classes)
        val bad = classes.method(VOICE_INIT)
        val before = bad.code()
        assertFailsWith<PatchException> { injectControl(SEND_AUDIO, mapOf(SEND_AUDIO to listOf(bad))) }
        assertEquals(before, bad.code())
        // With no route read, nothing is edited at all.
        sendAudioRoute = null
        val sender = classes.method(SYNTHETIC_SEND_AUDIO_SENDER)
        val senderBefore = sender.code()
        assertFailsWith<PatchException> { injectControl(SEND_AUDIO, mapOf(SEND_AUDIO to listOf(sender))) }
        assertEquals(senderBefore, sender.code())
    }
}
