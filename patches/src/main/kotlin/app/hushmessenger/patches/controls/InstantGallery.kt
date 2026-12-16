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
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import org.w3c.dom.Document
import org.w3c.dom.Element

internal const val INSTANT_GALLERY = "instant_gallery"
/** The Instants shutter's controller: its photo trigger and its press start and end, which time a held press. */
internal const val INSTANT_HOLD = "instant_hold"
internal const val INSTANT_PICK_ACTIVITY = "app.hushmessenger.extension.InstantPickActivity"

/** What the capture callback logs when copying the photo runs out of memory. Nothing else in Messenger logs it. */
internal const val INSTANT_PHOTO_COPY = "photo_copy"

/** The recipe the capture callback builds for the Instant it sends. */
internal const val INSTANT_CAPTURE_RECIPE = "Lcom/facebook/messaging/quicksnap/creation/engine/model/MsgrQuicksnapCaptureRecipe;"

/** The Instants composer, whose state the shutter's photo trigger reads before it takes the photo. */
internal const val INSTANT_COMPOSER = "Lcom/facebook/messaging/quicksnap/creation/composer/MsgrQuicksnapComposerFragment;"

private const val INSTANT_BITMAP = "Landroid/graphics/Bitmap;"
private const val INSTANT_GESTURES = "Landroid/view/GestureDetector\$OnGestureListener;"
private const val INSTANT_MOTION = "Landroid/view/MotionEvent;"
private const val INSTANT_SHUTTER_CALL = "Lapp/hushmessenger/extension/InstantGallery;->shutter()Z"
private const val INSTANT_PRESS_DOWN_CALL = "Lapp/hushmessenger/extension/InstantGallery;->pressDown(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)V"
private const val INSTANT_PRESS_UP_CALL = "Lapp/hushmessenger/extension/InstantGallery;->pressUp(Ljava/lang/Object;)V"
private const val INSTANT_COLLECTION_ADD = "Ljava/util/AbstractCollection;->add(Ljava/lang/Object;)Z"
private const val INSTANT_COLLECTION_REMOVE = "Ljava/util/AbstractCollection;->remove(Ljava/lang/Object;)Z"
private const val INSTANT_EXCEPTION = "Ljava/lang/Exception;"
private const val INSTANT_CAPTURE_CALL = "Lapp/hushmessenger/extension/InstantGallery;->capture(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)I"
private const val INSTANT_FRAME_CALL = "Lapp/hushmessenger/extension/InstantGallery;->frame(Landroid/graphics/Bitmap;)Landroid/graphics/Bitmap;"
private val INSTANT_STATIC_CALLS = setOf(Opcode.INVOKE_STATIC, Opcode.INVOKE_STATIC_RANGE)
private val INSTANT_INSTANCE_CALLS = setOf(Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_VIRTUAL_RANGE, Opcode.INVOKE_INTERFACE, Opcode.INVOKE_INTERFACE_RANGE)

private fun instantChanged(detail: String): Nothing =
    throw PatchException("Messenger controls: the Instants camera moved ($detail)")

private fun Instruction.instantArguments(): List<Int> = when (this) {
    is RegisterRangeInstruction -> (startRegister until startRegister + registerCount).toList()
    is FiveRegisterInstruction -> listOf(registerC, registerD, registerE, registerF, registerG).take(registerCount)
    else -> emptyList()
}

/**
 * The Instants camera's capture callback: an instance method, void, handed one object (the camera's result), that
 * builds the capture recipe for the Instant and logs "photo_copy" when copying the photo runs out of memory.
 */
internal fun Method.isInstantCapture(): Boolean {
    if (AccessFlags.STATIC.isSet(accessFlags) || returnType != "V" || parameterTypes.size != 1 ||
        !parameterTypes.single().toString().startsWith("L")) return false
    val code = implementation?.instructions ?: return false
    var copy = false
    var recipe = false
    for (instruction in code) {
        val reference = (instruction as? ReferenceInstruction)?.reference
        if (reference is StringReference && reference.string == INSTANT_PHOTO_COPY) copy = true
        if (reference is MethodReference && reference.definingClass == INSTANT_CAPTURE_RECIPE && reference.name == "<init>") recipe = true
    }
    return copy && recipe
}

/** Where a frame read ends, so the swap goes in at [at], and the register the frame is in there. */
internal data class InstantFrameRead(val at: Int, val register: Int)

/**
 * Each place the callback reads the camera's photo out of its result. Most builds call a static getter handed only the
 * result that returns a Bitmap; armv7 calls the result's own no-argument getter and casts what it hands back to a Bitmap.
 */
internal fun Method.instantFrameReads(): List<InstantFrameRead> {
    val code = implementation?.instructions?.toList() ?: return emptyList()
    val result = parameterRegister(1)
    val resultType = parameterTypes.single().toString()
    val reads = mutableListOf<InstantFrameRead>()
    for ((index, call) in code.withIndex()) {
        val method = (call as? ReferenceInstruction)?.reference as? MethodReference ?: continue
        if (call.instantArguments() != listOf(result)) continue
        val moved = code.getOrNull(index + 1)?.takeIf { it.opcode == Opcode.MOVE_RESULT_OBJECT } as? OneRegisterInstruction ?: continue
        val register = moved.registerA
        val getter = call.opcode in INSTANT_STATIC_CALLS && method.returnType == INSTANT_BITMAP &&
            method.parameterTypes.map { it.toString() } == listOf(resultType)
        if (getter) {
            reads += InstantFrameRead(index + 2, register)
            continue
        }
        if (call.opcode !in INSTANT_INSTANCE_CALLS || method.definingClass != resultType || method.parameterTypes.isNotEmpty() ||
            method.returnType != "Ljava/lang/Object;") continue
        val cast = code.getOrNull(index + 2)
        if (cast?.opcode == Opcode.CHECK_CAST && (cast as OneRegisterInstruction).registerA == register &&
            (cast as ReferenceInstruction).reference.toString() == INSTANT_BITMAP) reads += InstantFrameRead(index + 3, register)
    }
    return reads
}

internal fun findInstantGallery(classes: Iterable<ClassDef>): List<Method> = instantCaptures.methods(classes)

internal val instantCaptures = methodCheck { _, method -> method.isInstantCapture() }

/**
 * The callback, its frame reads, and that each read sits in a try block whose handler takes an Exception: a gallery
 * back-out throws from the first read, and that handler is Messenger's own drop of a capture it couldn't use.
 */
internal fun MutableMethod.validateInstantGallery(): List<InstantFrameRead> {
    if (!isInstantCapture()) instantChanged("${hookId()} isn't the capture callback")
    validateScratch()
    // Three locals for the entry check, which runs before the method has put anything in them.
    if (implementation!!.registerCount - 2 < 3) instantChanged("too few registers in ${hookId()}")
    val reads = instantFrameReads()
    if (reads.isEmpty() || reads.size > 4) instantChanged("${reads.size} photo reads in ${hookId()}")
    val code = implementation!!.instructions.toList()
    val addresses = IntArray(code.size + 1)
    for (i in code.indices) addresses[i + 1] = addresses[i] + code[i].codeUnits
    val landings = jumpTargets()
    if (0 in landings) instantChanged("a branch to the start of ${hookId()}")
    for (read in reads) {
        if (read.at in landings || read.at >= code.size) instantChanged("a branch to a photo read in ${hookId()}")
        // The read and the instruction after it both sit in one block that catches Exception.
        val caught = implementation!!.tryBlocks.any { block ->
            val range = block.startCodeAddress until block.startCodeAddress + block.codeUnitCount
            addresses[read.at - 1] in range && addresses[read.at] in range &&
                block.exceptionHandlers.any { it.exceptionType == INSTANT_EXCEPTION || it.exceptionType == null }
        }
        if (!caught) instantChanged("a photo read outside the capture's try block in ${hookId()}")
    }
    return reads
}

/**
 * With the switch on, a capture first asks the extension, which holds it and opens the gallery, then runs the callback
 * again once something is picked. Each photo read then goes through the extension, which hands back the pick on the
 * first read of that run (and throws on a back-out, into Messenger's own drop). Off, Pause and safe mode run the
 * callback as it is, and every read hands back the camera's own photo.
 */
internal fun MutableMethod.injectInstantGallery() {
    val reads = validateInstantGallery()
    // Bottom up, so the earlier indexes stay where they were read.
    for (read in reads.sortedByDescending { it.at }) {
        addInstructions(read.at, """
            invoke-static/range {v${read.register} .. v${read.register}}, $INSTANT_FRAME_CALL
            move-result-object v${read.register}
        """.trimIndent())
    }
    addInstructionsWithLabels(0, """
        move-object/from16 v0, p0
        move-object/from16 v1, p1
        const-string v2, "$name"
        invoke-static {v0, v1, v2}, $INSTANT_CAPTURE_CALL
        move-result v0
        if-eqz v0, :stock_capture
        return-void
    """.trimIndent(), ExternalLabel("stock_capture", getInstruction(0)))
}

/** A gesture listener's tap handler: onSingleTapUp(MotionEvent)Z on a class that is an OnGestureListener itself. */
internal fun Method.isInstantTap(cls: ClassDef): Boolean =
    name == "onSingleTapUp" && returnType == "Z" && parameterTypes.map { "$it" } == listOf(INSTANT_MOTION) &&
        !AccessFlags.STATIC.isSet(accessFlags) && INSTANT_GESTURES in cls.interfaces

/** A no-argument void instance method that reads or writes a field of the Instants composer: where a photo trigger is. */
internal fun Method.isInstantTrigger(): Boolean {
    if (AccessFlags.STATIC.isSet(accessFlags) || returnType != "V" || parameterTypes.isNotEmpty()) return false
    val code = implementation?.instructions ?: return false
    return code.any { ((it as? ReferenceInstruction)?.reference as? FieldReference)?.definingClass == INSTANT_COMPOSER }
}

internal val instantTaps = methodCheck { cls, method -> method.isInstantTap(cls) }
internal val instantTriggers = methodCheck { _, method -> method.isInstantTrigger() }

/** The photo trigger the shutter's tap calls, as hookId writes it, once [findInstantHold] found the one tap that does. */
internal var instantShutterCall: String? = null

/** What each of the shutter controller's hooks is. */
internal enum class InstantHoldRole { TRIGGER, PRESS_START, PRESS_END }

/**
 * A press start or end on the shutter's controller: an instance void method handed one object, the press's source
 * (a touch or the volume key), that it adds to the controller's set of presses or removes from it, once.
 */
internal fun Method.instantPressRole(): InstantHoldRole? {
    if (AccessFlags.STATIC.isSet(accessFlags) || returnType != "V" || parameterTypes.size != 1 ||
        !"${parameterTypes.single()}".startsWith("L")) return null
    val code = implementation?.instructions?.toList() ?: return null
    val source = parameterRegister(1)
    var adds = 0
    var removes = 0
    for (call in code) {
        if (call.opcode != Opcode.INVOKE_VIRTUAL || call.instantArguments().getOrNull(1) != source) continue
        when ("${(call as ReferenceInstruction).reference}") {
            INSTANT_COLLECTION_ADD -> adds++
            INSTANT_COLLECTION_REMOVE -> removes++
        }
    }
    return when {
        adds == 1 && removes == 0 -> InstantHoldRole.PRESS_START
        removes == 1 && adds == 0 -> InstantHoldRole.PRESS_END
        else -> null
    }
}

/**
 * The Instants shutter's controller. Instants has more than one shutter (the audience dial's, and the one in the middle
 * of the screen), and each hands its presses to one controller: a press start when a finger goes down, a press end when
 * it comes up, and the photo trigger, a no-argument method that checks the Instants composer, for a tap. The trigger is
 * the one such method a gesture listener's tap handler calls, exactly once across the app; its class's one press start
 * and one press end come with it.
 */
internal fun findInstantHold(classes: Iterable<ClassDef>): List<Method> {
    instantShutterCall = null
    val triggers = instantTriggers.sites(classes).associate { (cls, method) -> method.hookId() to (cls to method) }
    val sites = instantTaps.methods(classes).flatMap { tap ->
        tap.implementation?.instructions?.toList().orEmpty().mapNotNull { call ->
            val target = (call as? ReferenceInstruction)?.reference as? MethodReference
            if (call.opcode == Opcode.INVOKE_VIRTUAL && target != null && "$target" in triggers) "$target" else null
        }
    }
    val (owner, trigger) = triggers[sites.singleOrNull() ?: return emptyList()]!!
    val starts = owner.methods.filter { it.instantPressRole() == InstantHoldRole.PRESS_START }
    val ends = owner.methods.filter { it.instantPressRole() == InstantHoldRole.PRESS_END }
    if (starts.size != 1 || ends.size != 1) return emptyList()
    instantShutterCall = trigger.hookId()
    return listOf(trigger, starts.single(), ends.single())
}

/**
 * Which of the controller's hooks this is, when it's still the shape [injectInstantHold] needs: on the trigger's class,
 * nothing branching to its first instruction, and the locals its entry takes (one for the trigger's skip check, three
 * for the press start's call).
 */
internal fun MutableMethod.validateInstantHold(): InstantHoldRole {
    val trigger = instantShutterCall ?: instantChanged("no photo trigger in a tap handler")
    if (definingClass != trigger.substringBefore("->")) instantChanged("${hookId()} isn't on the shutter's controller")
    val role = when {
        hookId() == trigger -> InstantHoldRole.TRIGGER.takeIf {
            !AccessFlags.STATIC.isSet(accessFlags) && returnType == "V" && parameterTypes.isEmpty()
        }
        else -> instantPressRole()
    } ?: instantChanged("${hookId()} isn't the shutter's trigger or a press of it")
    if (0 in jumpTargets()) instantChanged("a branch to the start of ${hookId()}")
    val needed = when (role) {
        InstantHoldRole.TRIGGER -> 1
        InstantHoldRole.PRESS_START -> 3
        InstantHoldRole.PRESS_END -> 0
    }
    // An instance method's p0 is the register after its locals, so its number is how many locals there are.
    if (parameterRegister(0) < needed) instantChanged("too few registers in ${hookId()}")
    return role
}

/**
 * A press start tells the extension which press went down, and the trigger's name, so a press still down a long press
 * later can take its photo then. A press end tells it the press came up. The trigger asks first whether to skip: the
 * photo Messenger takes as a held press ends, since that press already took its photo.
 */
internal fun MutableMethod.injectInstantHold() {
    when (validateInstantHold()) {
        InstantHoldRole.TRIGGER -> addInstructionsWithLabels(0, """
            invoke-static {}, $INSTANT_SHUTTER_CALL
            move-result v0
            if-eqz v0, :stock_trigger
            return-void
        """.trimIndent(), ExternalLabel("stock_trigger", getInstruction(0)))
        InstantHoldRole.PRESS_START -> addInstructions(0, """
            move-object/from16 v0, p0
            move-object/from16 v1, p1
            const-string v2, "${instantShutterCall!!.substringAfter("->").substringBefore("(")}"
            invoke-static {v0, v1, v2}, $INSTANT_PRESS_DOWN_CALL
        """.trimIndent())
        InstantHoldRole.PRESS_END -> addInstructions(0, "invoke-static/range {p1 .. p1}, $INSTANT_PRESS_UP_CALL")
    }
}

/**
 * Declares the pick screen, since Messenger's launcher only starts Messenger's own screens, and a photo pick among what
 * Messenger looks for in other apps: Android hides them from Messenger unless its manifest names one.
 */
internal fun Document.addInstantGallery() {
    val root = documentElement ?: throw PatchException("Messenger controls: the manifest has no root")
    val application = getElementsByTagName("application").item(0) as? Element
        ?: throw PatchException("Messenger controls: expected one application")
    application.appendChild(createElement("activity").also { screen ->
        listOf("name" to INSTANT_PICK_ACTIVITY, "exported" to "false", "excludeFromRecents" to "true",
            "theme" to "@android:style/Theme.Translucent.NoTitleBar",
            "configChanges" to "orientation|screenSize|smallestScreenSize|screenLayout|keyboardHidden")
            .forEach { (name, value) -> screen.setAttribute("android:$name", value) }
    })
    val children = root.childNodes
    val queries = (0 until children.length).map { children.item(it) }.filterIsInstance<Element>().firstOrNull { it.tagName == "queries" }
        ?: createElement("queries").also { root.appendChild(it) }
    val intent = createElement("intent")
    intent.appendChild(createElement("action").also { it.setAttribute("android:name", "android.intent.action.PICK") })
    intent.appendChild(createElement("data").also { it.setAttribute("android:mimeType", "image/*") })
    queries.appendChild(intent)
}
