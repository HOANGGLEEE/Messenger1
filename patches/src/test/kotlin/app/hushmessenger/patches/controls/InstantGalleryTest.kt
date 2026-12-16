package app.hushmessenger.patches.controls

import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableExceptionHandler
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableTryBlock
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The capture callback under its 354 name, which the synthetic profile keeps. */
internal const val SYNTHETIC_INSTANT_CAPTURE = "LX/VKB;->EKR(LX/2rP;)V"

/** The shutter controller's photo trigger, press start and press end, under the synthetic profile's names. */
internal const val SYNTHETIC_INSTANT_TRIGGER = "LX/VKs;->A07()V"
internal const val SYNTHETIC_INSTANT_PRESS_START = "LX/VKs;->A09(LX/VKp;)V"
internal const val SYNTHETIC_INSTANT_PRESS_END = "LX/VKs;->A08(LX/VKp;)V"
internal val SYNTHETIC_INSTANT_HOLD = setOf(SYNTHETIC_INSTANT_TRIGGER, SYNTHETIC_INSTANT_PRESS_START, SYNTHETIC_INSTANT_PRESS_END)

private const val CAPTURE_OWNER = "LX/VKB;"
private const val CAPTURE_RESULT = "LX/2rP;"
private const val ARMV7_RESULT = "LX/2rp;"
private const val SEND_OWNER = "LX/Tk7;"
private const val SEND_ID = "LX/TkV;"
private const val CROP_SPEC = "LX/Tj3;"
private const val BITMAP = "Landroid/graphics/Bitmap;"
private const val FRAME_GETTER = "LX/T5d;->A0S($CAPTURE_RESULT)$BITMAP"
private const val ARMV7_GETTER = "$ARMV7_RESULT->A09()Ljava/lang/Object;"
private const val CAPTURE_CALL = "Lapp/hushmessenger/extension/InstantGallery;->capture(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)I"
private const val FRAME_CALL = "Lapp/hushmessenger/extension/InstantGallery;->frame($BITMAP)$BITMAP"
private const val SHUTTER_CALL = "Lapp/hushmessenger/extension/InstantGallery;->shutter()Z"
private const val PRESS_DOWN_CALL = "Lapp/hushmessenger/extension/InstantGallery;->pressDown(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)V"
private const val PRESS_UP_CALL = "Lapp/hushmessenger/extension/InstantGallery;->pressUp(Ljava/lang/Object;)V"
private const val SOURCE = "LX/VKp;"
private const val PRESSES = "Ljava/util/EnumSet;"
private const val ADD = "Ljava/util/AbstractCollection;->add(Ljava/lang/Object;)Z"
private const val REMOVE = "Ljava/util/AbstractCollection;->remove(Ljava/lang/Object;)Z"

private const val TAP_OWNER = "LX/VKt;"
private const val DIAL = "LX/VKr;"
private const val TRIGGER_OWNER = "LX/VKs;"
private const val TRIGGER = "$TRIGGER_OWNER->A07()V"
private const val MOTION = "Landroid/view/MotionEvent;"
private const val GESTURES = "Landroid/view/GestureDetector\$OnGestureListener;"

private fun staticRead(register: Int) = "invoke-static {p1}, $FRAME_GETTER\nmove-result-object v$register"
private fun armv7Read(register: Int) = "invoke-virtual {p1}, $ARMV7_GETTER\nmove-result-object v$register\ncheck-cast v$register, $BITMAP"

/**
 * EKR cut down from 354 (12 registers, so p0 is v10 and p1 v11): the send owner admits the capture or it returns, then
 * inside one try the photo is read and cropped, read again and recycled, and the recipe goes out. The try's handlers
 * log "photo_copy" on an OutOfMemoryError and drop the capture on any other Exception.
 */
private fun captureBody(read: (Int) -> String = ::staticRead) = """
    const/4 v9, 0x0
    iget-object v8, p0, $CAPTURE_OWNER->A03:$SEND_OWNER
    iget-object v7, p0, $CAPTURE_OWNER->A02:$SEND_ID
    invoke-virtual {v8, v7}, $SEND_OWNER->A0T($SEND_ID)Z
    move-result v0
    if-eqz v0, :done
    FIRST_READ
    iget-object v1, p0, $CAPTURE_OWNER->A01:$CROP_SPEC
    invoke-static {v5, v1}, $CAPTURE_OWNER->A00($BITMAP$CROP_SPEC)$BITMAP
    move-result-object v1
    SECOND_READ
    invoke-virtual {v0}, $BITMAP->recycle()V
    const-string v4, ""
    new-instance v0, $INSTANT_CAPTURE_RECIPE
    invoke-direct {v0, v4}, $INSTANT_CAPTURE_RECIPE-><init>(Ljava/lang/String;)V
    iput-object v0, p0, $CAPTURE_OWNER->A04:$INSTANT_CAPTURE_RECIPE
    return-void
    move-exception v1
    const-string v0, "$INSTANT_PHOTO_COPY"
    invoke-static {v8, v0, v1}, $SEND_OWNER->A0J(${SEND_OWNER}Ljava/lang/String;Ljava/lang/Throwable;)V
    invoke-virtual {v8, v7}, $SEND_OWNER->A0P($SEND_ID)V
    return-void
    invoke-virtual {v8, v7}, $SEND_OWNER->A0P($SEND_ID)V
    return-void
    :done
    return-void
""".trimIndent().replace("FIRST_READ", read(5)).replace("SECOND_READ", read(0))

/** The smallest callback the patch can take: the read, the recipe and the log, with locals v0 and v1 only. */
private val COMPACT_BODY = """
    ONLY_READ
    invoke-virtual {v1}, $BITMAP->recycle()V
    const-string v1, ""
    new-instance v0, $INSTANT_CAPTURE_RECIPE
    invoke-direct {v0, v1}, $INSTANT_CAPTURE_RECIPE-><init>(Ljava/lang/String;)V
    return-void
    move-exception v1
    const-string v0, "$INSTANT_PHOTO_COPY"
    return-void
    return-void
""".trimIndent().replace("ONLY_READ", staticRead(1))

private fun Instruction.isRead() = (this as? ReferenceInstruction)?.reference?.toString() in setOf(FRAME_GETTER, ARMV7_GETTER)

/**
 * The callback built from [body], with one try from a photo read ([from] picks which, the first by default) up to the
 * first return after it. Its handlers take an OutOfMemoryError at the move-exception and then [caught] right after
 * that handler's return, the way 587 lays EKR out.
 */
private fun capture(
    body: String = captureBody(),
    id: String = SYNTHETIC_INSTANT_CAPTURE,
    registers: Int = 12,
    flags: Int = AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
    caught: String? = "Ljava/lang/Exception;",
    from: Int = 0,
): MutableMethod {
    val plain = fixtureMethod(id, body, registers, flags)
    val code = plain.implementation!!.instructions.toList()
    val address = IntArray(code.size + 1).also { for (i in code.indices) it[i + 1] = it[i] + code[i].codeUnits }
    val start = code.indices.filter { code[it].isRead() }.getOrElse(from) { 0 }
    val until = (start until code.size).first { code[it].opcode == Opcode.RETURN_VOID }
    val oom = code.indexOfFirst { it.opcode == Opcode.MOVE_EXCEPTION }
    val failed = (oom until code.size).first { code[it].opcode == Opcode.RETURN_VOID } + 1
    val handlers = listOf(ImmutableExceptionHandler("Ljava/lang/OutOfMemoryError;", address[oom]), ImmutableExceptionHandler(caught, address[failed]))
    return MutableMethod(ImmutableMethod(plain.definingClass, plain.name, plain.parameters, plain.returnType, plain.accessFlags, null, null,
        ImmutableMethodImplementation(registers, code, listOf(ImmutableTryBlock(address[start], address[until] - address[start], handlers)), null)))
}

private fun fixture(method: MutableMethod = capture()): List<MutableClass> = listOf(fixtureClass(method.definingClass, listOf(method)))

/**
 * Rv5's onSingleTapUp cut down from 588 (5 registers, so p0 is v3 and p1 v4): the dial checks the tap landed on the
 * shutter, then the controller's photo trigger takes the photo. The one tap handler that calls it names the controller.
 */
private val TAP_BODY = """
    iget-object v0, p0, $TAP_OWNER->A00:$DIAL
    invoke-virtual {p1}, $MOTION->getX()F
    move-result v1
    invoke-virtual {p1}, $MOTION->getY()F
    move-result v2
    invoke-static {v0, v1, v2}, $DIAL->A05(${DIAL}FF)Z
    move-result v1
    if-eqz v1, :missed
    iget-object v0, v0, $DIAL->A06:$TRIGGER_OWNER
    invoke-virtual {v0}, $TRIGGER
    const/4 v0, 0x1
    return v0
    :missed
    const/4 v0, 0x0
    return v0
""".trimIndent()

/** Rr7.A07 cut down: the photo trigger checks the Instants composer before it takes the photo. */
private val TRIGGER_BODY = """
    iget-object v0, p0, $TRIGGER_OWNER->A03:$INSTANT_COMPOSER
    iget-boolean v0, v0, $INSTANT_COMPOSER->A1n:Z
    return-void
""".trimIndent()

/** Rr7.A09 cut down from 588 (5 registers, so p0 is v3 and p1 v4): a press starts by joining the controller's presses. */
private val PRESS_START_BODY = """
    iget-object v1, p0, $TRIGGER_OWNER->A04:$PRESSES
    invoke-virtual {v1, p1}, $ADD
    move-result v0
    if-eqz v0, :already
    invoke-virtual {p0}, $TRIGGER_OWNER->A02()V
    :already
    return-void
""".trimIndent()

/** Rr7.A08 cut down to no locals at all (2 registers, so p0 is v0 and p1 v1): a press ends by leaving the presses. */
private val PRESS_END_BODY = """
    iget-object p0, p0, $TRIGGER_OWNER->A04:$PRESSES
    invoke-virtual {p0, p1}, $REMOVE
    return-void
""".trimIndent()

private fun tap(body: String = TAP_BODY, id: String = "$TAP_OWNER->onSingleTapUp($MOTION)Z", registers: Int = 5) =
    fixtureMethod(id, body, registers)

private fun trigger(body: String = TRIGGER_BODY, id: String = TRIGGER, registers: Int = 2) = fixtureMethod(id, body, registers)

private fun pressStart(body: String = PRESS_START_BODY, id: String = SYNTHETIC_INSTANT_PRESS_START, registers: Int = 5) =
    fixtureMethod(id, body, registers)

private fun pressEnd(body: String = PRESS_END_BODY, id: String = SYNTHETIC_INSTANT_PRESS_END) = fixtureMethod(id, body, registers = 2)

/**
 * The shutter's listener, a gesture listener unless [interfaces] says otherwise, and the controller: its trigger, its
 * press start and end (each left out when null), and [more] of its methods.
 */
private fun holdFixture(
    tap: MutableMethod = tap(),
    trigger: MutableMethod = trigger(),
    start: MutableMethod? = pressStart(),
    end: MutableMethod? = pressEnd(),
    more: List<MutableMethod> = emptyList(),
    interfaces: List<String> = listOf(GESTURES),
): List<MutableClass> = listOf(fixtureClass(tap.definingClass, listOf(tap), interfaces = interfaces),
    fixtureClass(trigger.definingClass, listOfNotNull(trigger, start, end) + more))

/** The capture handler and the shutter's controller, for the complete discovery fixture. */
internal fun instantGalleryFixture(): List<MutableClass> = fixture() + holdFixture()

private fun Method.code() = implementation!!.instructions.toList()

/** Whether the instruction at [index] sits in a try one of whose handlers takes an Exception. */
private fun Method.caughtAt(index: Int): Boolean {
    val address = code().take(index).sumOf { it.codeUnits }
    return implementation!!.tryBlocks.any { block ->
        address >= block.startCodeAddress && address < block.startCodeAddress + block.codeUnitCount &&
            block.exceptionHandlers.any { it.exceptionType == null || it.exceptionType == "Ljava/lang/Exception;" }
    }
}

private fun Instruction.reference() = (this as? ReferenceInstruction)?.reference?.toString()

class InstantGalleryTest {
    @AfterTest fun reset() {
        activeProfile = SYNTHETIC_PROFILE
    }

    private fun found(classes: List<MutableClass>) = mirroredControls(classes).getValue(INSTANT_GALLERY)

    private fun foundHold(classes: List<MutableClass>) = mirroredControls(classes).getValue(INSTANT_HOLD)

    @Test fun findsTheShuttersController() {
        assertEquals(listOf(SYNTHETIC_INSTANT_TRIGGER, SYNTHETIC_INSTANT_PRESS_START, SYNTHETIC_INSTANT_PRESS_END),
            foundHold(holdFixture()).map { it.hookId() })
        assertEquals(TRIGGER, instantShutterCall)
        validateControls(mirroredControls(holdFixture()), setOf(INSTANT_HOLD))
        assertEquals(SYNTHETIC_INSTANT_HOLD, SYNTHETIC_PROFILE.hooks.getValue(INSTANT_HOLD))
        assertEquals(setOf("LX/Rr7;->A07()V", "LX/Rr7;->A08(LX/R3b;)V", "LX/Rr7;->A09(LX/R3b;)V"), BASE_PROFILE.hooks.getValue(INSTANT_HOLD))
        assertEquals(InstantHoldRole.TRIGGER, trigger().validateInstantHold())
        assertEquals(InstantHoldRole.PRESS_START, pressStart().validateInstantHold())
        // The press end only hands on its own parameter, so it needs no locals.
        assertEquals(InstantHoldRole.PRESS_END, pressEnd().validateInstantHold())
    }

    @Test fun controllerLookalikesAreNotFound() {
        val other = "LX/VKq;->A07()V"
        val elsewhere = "LX/VKo;"
        val cases = mapOf(
            "not a gesture listener" to holdFixture(interfaces = emptyList()),
            "a trigger that doesn't touch the composer" to holdFixture(trigger = trigger(TRIGGER_BODY.replace(INSTANT_COMPOSER, "LX/Zq1;"))),
            "a static trigger" to holdFixture(tap(TAP_BODY.replace("invoke-virtual {v0}, $TRIGGER", "invoke-static {v0}, $TRIGGER_OWNER->A07(${TRIGGER_OWNER})V")),
                trigger(TRIGGER_BODY.replace("p0", "v1"), "$TRIGGER_OWNER->A07(${TRIGGER_OWNER})V")),
            "a trigger that takes something" to holdFixture(tap(TAP_BODY.replace("invoke-virtual {v0}, $TRIGGER", "invoke-virtual {v0, v1}, $TRIGGER_OWNER->A07(Z)V")),
                trigger(id = "$TRIGGER_OWNER->A07(Z)V", registers = 3)),
            "the long press handler" to holdFixture(tap(id = "$TAP_OWNER->onLongPress($MOTION)Z")),
            "two tap handlers call the trigger" to holdFixture() + holdFixture(tap(id = "LX/VKu;->onSingleTapUp($MOTION)Z"), trigger(id = other))
                .filter { it.type == "LX/VKu;" },
            "the trigger twice" to holdFixture(tap(TAP_BODY.replace("const/4 v0, 0x1\nreturn v0", "invoke-virtual {v0}, $TRIGGER\nconst/4 v0, 0x1\nreturn v0"))),
            "no press start" to holdFixture(start = null),
            "no press end" to holdFixture(end = null),
            "two press starts" to holdFixture(more = listOf(pressStart(id = "$TRIGGER_OWNER->A0A($SOURCE)V"))),
            "two press ends" to holdFixture(more = listOf(pressEnd(id = "$TRIGGER_OWNER->A0B($SOURCE)V"))),
            "a press that joins and leaves" to holdFixture(start = pressStart(PRESS_START_BODY.replace(":already\n",
                ":already\ninvoke-virtual {v1, p1}, $REMOVE\nmove-result v0\n"))),
            "a press that joins twice" to holdFixture(start = pressStart(PRESS_START_BODY.replace(":already\n",
                ":already\ninvoke-virtual {v1, p1}, $ADD\nmove-result v0\n"))),
            "a press start that adds something else" to holdFixture(start = pressStart(PRESS_START_BODY.replace("{v1, p1}", "{v1, p0}"))),
            "a press start that returns something" to holdFixture(start = pressStart(PRESS_START_BODY.replace("return-void", "return v0"),
                "$TRIGGER_OWNER->A09($SOURCE)Z")),
            "the press end on another class" to holdFixture(end = null) +
                fixtureClass(elsewhere, listOf(pressEnd(PRESS_END_BODY.replace(TRIGGER_OWNER, elsewhere), "$elsewhere->A08($SOURCE)V"))),
        )
        for ((case, classes) in cases) {
            assertTrue(foundHold(classes).isEmpty(), case)
            assertFailsWith<PatchException>(case) { validateControls(mirroredControls(classes), setOf(INSTANT_HOLD)) }
        }
    }

    // Found, but each would break the photo or the press it hooks, so the hold is refused and nothing is edited.
    @Test fun aControllerItCantEditSafelyIsRefused() {
        val looped = trigger(":top\n$TRIGGER_BODY".replace("return-void", "if-nez v0, :top\nreturn-void"))
        val bare = trigger(TRIGGER_BODY.replace("v0", "p0"), registers = 1)
        val cramped = pressStart(registers = 4)
        val cases = mapOf(
            "a branch to the trigger's start" to (looped to holdFixture(trigger = looped)),
            "a trigger with no locals" to (bare to holdFixture(trigger = bare)),
            "a press start with two locals" to (cramped to holdFixture(start = cramped)),
        )
        for ((case, refused) in cases) {
            val (method, classes) = refused
            // Found all the same, and CompatReport, which the mirror holds to the patch's proof, refuses it too.
            assertEquals(3, foundHold(classes).size, case)
            assertFailsWith<PatchException>(case) { method.validateInstantHold() }
        }
        foundHold(holdFixture(trigger = looped))
        val before = looped.code()
        assertFailsWith<PatchException> { injectControl(INSTANT_HOLD, mapOf(INSTANT_HOLD to listOf(looped))) }
        assertEquals(before, looped.code())
        // Only the controller's own methods, and only once the tap named it.
        assertFailsWith<PatchException> { trigger(id = "LX/VKo;->A07()V").validateInstantHold() }
        instantShutterCall = null
        assertFailsWith<PatchException> { trigger().validateInstantHold() }
    }

    @Test fun eachPressIsTimedAndAHeldPressesOwnPhotoIsAsked() {
        foundHold(holdFixture())
        val methods = listOf(trigger(), pressStart(), pressEnd())
        val before = methods.map { it.code() }
        injectControl(INSTANT_HOLD, mapOf(INSTANT_HOLD to methods))
        val (trigger, start, end) = methods.map { it.code() }
        // The trigger asks first, and goes on to the photo as it was unless the extension says this one is skipped.
        assertEquals(SHUTTER_CALL, trigger[0].reference())
        assertEquals(Opcode.MOVE_RESULT, trigger[1].opcode)
        assertEquals(0, (trigger[1] as OneRegisterInstruction).registerA)
        assertEquals(Opcode.IF_EQZ, trigger[2].opcode)
        assertEquals(4, trigger.branchTarget(2))
        assertEquals(Opcode.RETURN_VOID, trigger[3].opcode)
        assertEquals(before[0].map { it.opcode }, trigger.drop(4).map { it.opcode })
        // The press start hands over the controller, the press's source and the trigger's name.
        assertEquals(listOf(0 to 3, 1 to 4), start.take(2).map { (it as TwoRegisterInstruction).let { move -> move.registerA to move.registerB } })
        assertEquals(listOf(Opcode.MOVE_OBJECT_FROM16, Opcode.MOVE_OBJECT_FROM16, Opcode.CONST_STRING), start.take(3).map { it.opcode })
        assertEquals("A07", ((start[2] as ReferenceInstruction).reference as StringReference).string)
        assertEquals(PRESS_DOWN_CALL, start[3].reference())
        assertEquals(before[1].map { it.opcode }, start.drop(4).map { it.opcode })
        // The press end hands over its source from p1, with no locals of its own.
        val call = end[0] as RegisterRangeInstruction
        assertEquals(PRESS_UP_CALL, end[0].reference())
        assertEquals(1 to 1, call.startRegister to call.registerCount)
        assertEquals(before[2].map { it.opcode }, end.drop(1).map { it.opcode })
    }

    @Test fun findsTheCaptureCallback() {
        assertEquals(listOf(SYNTHETIC_INSTANT_CAPTURE), found(fixture()).map { it.hookId() })
        validateControls(mirroredControls(fixture()), setOf(INSTANT_GALLERY))
        assertEquals(setOf(SYNTHETIC_INSTANT_CAPTURE), SYNTHETIC_PROFILE.hooks.getValue(INSTANT_GALLERY))
        assertEquals(setOf("LX/S4K;->Eut(LX/2Wr;)V"), BASE_PROFILE.hooks.getValue(INSTANT_GALLERY))
        assertEquals(listOf(InstantFrameRead(8, 5), InstantFrameRead(13, 0)), capture().validateInstantGallery())
    }

    // armv7 reads the photo through the result's own getter and a cast.
    @Test fun findsTheArmv7Reads() {
        val method = capture(captureBody(::armv7Read).replace(CAPTURE_RESULT, ARMV7_RESULT), "LX/MNd;->EKq($ARMV7_RESULT)V")
        assertEquals(listOf("LX/MNd;->EKq($ARMV7_RESULT)V"), found(fixture(method)).map { it.hookId() })
        assertEquals(listOf(InstantFrameRead(9, 5), InstantFrameRead(15, 0)), method.validateInstantGallery())
    }

    // Three locals are enough for the entry check, even when the callback itself uses two.
    @Test fun aCompactCallbackWithThreeLocalsIsTaken() {
        val method = capture(COMPACT_BODY, registers = 5)
        assertEquals(listOf(SYNTHETIC_INSTANT_CAPTURE), found(fixture(method)).map { it.hookId() })
        assertEquals(listOf(InstantFrameRead(2, 1)), method.validateInstantGallery())
    }

    @Test fun lookalikesAreNotFound() {
        val cases = mapOf(
            "no photo_copy log" to capture(captureBody().replace("\"$INSTANT_PHOTO_COPY\"", "\"photo_paste\"")),
            "no capture recipe" to capture(captureBody().replace(INSTANT_CAPTURE_RECIPE, "LX/Zq1;")),
            "a static method" to capture(captureBody().replace("{p1}", "{p0}"), flags = AccessFlags.PUBLIC.value or AccessFlags.STATIC.value),
            "two parameters" to capture(id = "$CAPTURE_OWNER->EKR(${CAPTURE_RESULT}I)V", registers = 13),
            "a result that isn't an object" to capture(id = "$CAPTURE_OWNER->EKR(I)V"),
            "a value returned" to capture(id = "$CAPTURE_OWNER->EKR($CAPTURE_RESULT)Z"),
        )
        for ((case, method) in cases) {
            assertTrue(found(fixture(method)).isEmpty(), case)
            assertFailsWith<PatchException>(case) { validateControls(mirroredControls(fixture(method)), setOf(INSTANT_GALLERY)) }
        }
    }

    // A callback whose reads can't all be swapped and dropped through Messenger's own handler gets no hook, and
    // CompatReport refuses the build the same way (found() checks the two agree).
    @Test fun aCallbackOfAnotherShapeIsRefused() {
        val cases = mapOf(
            "the first read outside the try" to capture(from = 1),
            "a handler for less than Exception" to capture(caught = "Ljava/lang/IllegalArgumentException;"),
            "no photo read" to capture(captureBody().replace("invoke-static {p1}, $FRAME_GETTER", "invoke-static {p0}, LX/T5d;->A0S($CAPTURE_OWNER)$BITMAP")),
            "five photo reads" to capture(captureBody().replace("invoke-virtual {v0}, $BITMAP->recycle()V",
                listOf(2, 3, 4).joinToString("\n") { staticRead(it) } + "\ninvoke-virtual {v0}, $BITMAP->recycle()V")),
            "a branch to the start" to capture(":start\n" + captureBody().replace(":done\nreturn-void", ":done\ngoto :start")),
            "a branch onto a read's end" to capture(captureBody().replace("if-eqz v0, :done", "if-nez v9, :cropped\nif-eqz v0, :done")
                .replace("iget-object v1, p0, $CAPTURE_OWNER->A01", ":cropped\niget-object v1, p0, $CAPTURE_OWNER->A01")),
            "two locals" to capture(COMPACT_BODY, registers = 4),
        )
        for ((case, method) in cases) {
            assertEquals(listOf(SYNTHETIC_INSTANT_CAPTURE), found(fixture(method)).map { it.hookId() }, case)
            assertFailsWith<PatchException>(case) { method.validateInstantGallery() }
        }
    }

    @Test fun theCaptureAsksFirstAndEachReadGoesThroughTheExtension() {
        val method = capture()
        val before = method.code()
        injectControl(INSTANT_GALLERY, mapOf(INSTANT_GALLERY to listOf(method)))
        val code = method.code()
        assertEquals(listOf(Opcode.MOVE_OBJECT_FROM16, Opcode.MOVE_OBJECT_FROM16, Opcode.CONST_STRING, Opcode.INVOKE_STATIC, Opcode.MOVE_RESULT,
            Opcode.IF_EQZ, Opcode.RETURN_VOID), code.take(7).map { it.opcode })
        assertEquals(listOf(0 to 10, 1 to 11), code.take(2).map { (it as TwoRegisterInstruction).registerA to it.registerB })
        assertEquals("EKR", ((code[2] as ReferenceInstruction).reference as StringReference).string)
        assertEquals(CAPTURE_CALL, code[3].reference())
        // Off, Pause and safe mode fall through to the stock first instruction.
        assertEquals(7, code.branchTarget(5))
        // Each read hands its photo to the extension, in the read's own register, before anything uses it.
        for ((at, register) in listOf(8 + 7 to 5, 13 + 9 to 0)) {
            val call = code[at] as RegisterRangeInstruction
            assertEquals(FRAME_CALL, code[at].reference())
            assertEquals(register to 1, call.startRegister to call.registerCount)
            assertEquals(Opcode.MOVE_RESULT_OBJECT, code[at + 1].opcode)
            assertEquals(register, (code[at + 1] as OneRegisterInstruction).registerA)
            // A back-out throws from here into Messenger's own drop of the capture.
            assertTrue(method.caughtAt(at), "frame call at $at")
        }
        assertEquals(before.map { it.opcode }, (code.drop(7).take(8) + code.drop(17).take(5) + code.drop(24)).map { it.opcode })
    }

    @Test fun aRefusedCallbackIsLeftAsItWas() {
        val bad = capture(from = 1)
        val before = bad.code()
        assertFailsWith<PatchException> { injectControl(INSTANT_GALLERY, mapOf(INSTANT_GALLERY to listOf(bad))) }
        assertEquals(before, bad.code())
    }

    @Test fun everySupportedBuildSwapsEachPhotoRead() {
        val root = System.getenv("HUSH_NATIVE_FIXTURES")
        assumeTrue(root != null, "Set HUSH_NATIVE_FIXTURES to the exact stock fixture directory")
        val apks = Files.list(Path.of(root!!)).use { it.filter { p -> p.toString().endsWith(".apk") }.sorted().toList() }
        assertEquals(controlProfiles.size, apks.size)
        for (apk in apks) {
            val code = apk.fileName.toString().substringBeforeLast(".apk").substringAfterLast('-')
            activeProfile = controlProfileFor(code)
            val dex = DexFileFactory.loadDexContainer(apk.toFile(), Opcodes.forApi(35))
            val classes = dex.dexEntryNames.flatMap { dex.getEntry(it)!!.dexFile.classes }
            val hooks = findInstantGallery(classes)
            assertEquals(activeProfile.hooks.getValue(INSTANT_GALLERY), hooks.map { it.hookId() }.toSet(), code)
            validateControls(mapOf(INSTANT_GALLERY to hooks), setOf(INSTANT_GALLERY))
            val method = MutableMethod(hooks.single())
            val before = method.code()
            val reads = method.validateInstantGallery()
            assertEquals(3, reads.size, code)
            method.injectInstantGallery()
            val after = method.code()
            assertEquals(CAPTURE_CALL, after[3].reference(), code)
            val frames = after.indices.filter { after[it].reference() == FRAME_CALL }
            assertEquals(reads.map { it.register }, frames.map { (after[it] as RegisterRangeInstruction).startRegister }, code)
            assertTrue(frames.all { method.caughtAt(it) }, code)
            val stock = after.drop(7).filterIndexed { i, _ -> (i + 7) !in frames.flatMap { listOf(it, it + 1) } }
            assertEquals(before.map { it.opcode }.filter { it != Opcode.NOP }, stock.map { it.opcode }.filter { it != Opcode.NOP }, code)
        }
    }
}
