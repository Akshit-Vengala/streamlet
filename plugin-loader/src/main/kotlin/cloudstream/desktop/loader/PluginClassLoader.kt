package cloudstream.desktop.loader

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import java.io.File
import java.net.URLClassLoader
import java.security.CodeSource
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * Loads an extension's classes so that Android API this app does not have cannot stop it from loading. Extensions are
 * built against all of Android; the shim covers only part of it, and one unknown call used to fail the whole update.
 *
 * As each class is loaded, its calls and field reads of missing `android.*` / `androidx.*` members are replaced by
 * "do nothing, return 0 / false / empty text / null", and missing classes of those packages become empty ones. Decided here and not
 * during conversion, so a cached jar uses the real member as soon as the shim gains it. CloudStream's own API is left
 * alone: a wrong answer there would hide a real incompatibility.
 *
 * [api] is where the app's classes are looked up (unlike [parent], without the safety filter).
 */
internal class PluginClassLoader(jar: File, parent: ClassLoader, private val api: ClassLoader) :
    URLClassLoader(arrayOf(jar.toURI().toURL()), parent) {
    private val zip = ZipFile(jar)
    private val source = CodeSource(jar.toURI().toURL(), null as Array<java.security.cert.Certificate>?)
    private val known = ConcurrentHashMap<String, Boolean>()
    /** Missing types used as interfaces (an empty class there would be an IncompatibleClassChangeError). */
    private val interfaces = ConcurrentHashMap.newKeySet<String>()
    private val missing = ConcurrentHashMap.newKeySet<String>()

    /** What was replaced so far (classes load lazily, so this grows while the extension runs). */
    val replaced: Set<String> get() = missing

    override fun findClass(name: String): Class<*> {
        val path = name.replace('.', '/')
        val bytes = zip.getEntry("$path.class")?.let { e -> zip.getInputStream(e).use { it.readBytes() } }
        if (bytes != null) {
            val fixed = try { adapt(bytes) } catch (e: Exception) { bytes }
            return defineClass(name, fixed, 0, fixed.size, source)
        }
        if (!isAndroid(path) || appHas(path)) return super.findClass(name)
        missing += path
        val empty = emptyClass(path)
        return defineClass(name, empty, 0, empty.size, source)
    }

    override fun close() { zip.close(); super.close() }

    private fun isAndroid(path: String) =
        path.startsWith("android/") || path.startsWith("androidx/") || path.startsWith("com/google/android/")

    private fun appClass(path: String): Class<*>? =
        try { Class.forName(path.replace('/', '.'), false, api) } catch (e: ClassNotFoundException) { null } catch (e: LinkageError) { null }

    private fun appHas(path: String) = known.getOrPut(path) { appClass(path) != null }

    /** True when the app lacks this member of an Android class that the extension does not bring itself. */
    private fun lacks(owner: String, name: String, desc: String, field: Boolean): Boolean {
        if (!isAndroid(owner) || zip.getEntry("$owner.class") != null) return false
        return !known.getOrPut("$owner.$name$desc") {
            val c = appClass(owner) ?: return@getOrPut false
            // A class whose own signatures cannot be resolved: assume the member is there rather than drop a real one.
            try { hasMember(c, name, desc, field) } catch (e: LinkageError) { true }
        }
    }

    private fun hasMember(c: Class<*>, name: String, desc: String, field: Boolean): Boolean {
        if (name == "<init>") return c.declaredConstructors.any { Type.getConstructorDescriptor(it) == desc }
        val here = if (field) c.declaredFields.any { it.name == name && Type.getDescriptor(it.type) == desc }
            else c.declaredMethods.any { it.name == name && Type.getMethodDescriptor(it) == desc }
        return here || c.superclass?.let { hasMember(it, name, desc, field) } == true ||
            c.interfaces.any { hasMember(it, name, desc, field) } ||
            (c.isInterface && !field && hasMember(Any::class.java, name, desc, false))
    }

    private fun adapt(bytes: ByteArray): ByteArray {
        val reader = ClassReader(bytes)
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        var changed = false
        reader.accept(object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visit(v: Int, access: Int, name: String, sig: String?, superName: String?, itf: Array<out String>?) {
                itf?.filterTo(interfaces) { isAndroid(it) }
                super.visit(v, access, name, sig, superName, itf)
            }

            override fun visitMethod(access: Int, name: String, desc: String, sig: String?, ex: Array<out String>?): MethodVisitor =
                object : MethodVisitor(Opcodes.ASM9, super.visitMethod(access, name, desc, sig, ex)) {
                    override fun visitMethodInsn(op: Int, owner: String, name: String, desc: String, itf: Boolean) {
                        if (itf && isAndroid(owner)) interfaces += owner
                        // A constructor can only be swapped for the no-argument one (an empty class always has it).
                        val init = name == "<init>"
                        if (!lacks(owner, name, desc, false) ||
                            (init && (desc == "()V" || (appHas(owner) && lacks(owner, name, "()V", false))))
                        ) return super.visitMethodInsn(op, owner, name, desc, itf)
                        changed = true; missing += "$owner.$name$desc"
                        Type.getArgumentTypes(desc).reversed().forEach { pop(it) }
                        if (init) return super.visitMethodInsn(op, owner, name, "()V", false)
                        val ret = Type.getReturnType(desc)
                        // Builder style (returns its own type): hand the object back, so call chains go on.
                        if (op != Opcodes.INVOKESTATIC) { if (ret.internalNameOrNull() == owner) return; visitInsn(Opcodes.POP) }
                        pushDefault(ret)
                    }

                    override fun visitFieldInsn(op: Int, owner: String, name: String, desc: String) {
                        if (!lacks(owner, name, desc, true)) return super.visitFieldInsn(op, owner, name, desc)
                        changed = true; missing += "$owner.$name"
                        val t = Type.getType(desc)
                        if (op == Opcodes.PUTFIELD || op == Opcodes.PUTSTATIC) pop(t)
                        if (op == Opcodes.GETFIELD || op == Opcodes.PUTFIELD) visitInsn(Opcodes.POP)
                        if (op == Opcodes.GETFIELD || op == Opcodes.GETSTATIC) pushDefault(t)
                    }

                    private fun Type.internalNameOrNull() = if (sort == Type.OBJECT) internalName else null
                    private fun pop(t: Type) = visitInsn(if (t.size == 2) Opcodes.POP2 else Opcodes.POP)
                    private fun pushDefault(t: Type) {
                        when (t.sort) {
                            Type.VOID -> {}
                            Type.LONG -> visitInsn(Opcodes.LCONST_0)
                            Type.DOUBLE -> visitInsn(Opcodes.DCONST_0)
                            Type.FLOAT -> visitInsn(Opcodes.FCONST_0)
                            // Android's text values (Build.*, ...) are practically never null, and callers rely on it.
                            Type.OBJECT, Type.ARRAY -> if (t.descriptor == "Ljava/lang/String;" || t.descriptor == "Ljava/lang/CharSequence;") visitLdcInsn("")
                                else visitInsn(Opcodes.ACONST_NULL)
                            else -> visitInsn(Opcodes.ICONST_0)
                        }
                    }
                }
        }, 0)
        return if (changed) writer.toByteArray() else bytes
    }

    private fun emptyClass(path: String): ByteArray {
        val w = ClassWriter(ClassWriter.COMPUTE_MAXS)
        val itf = path in interfaces
        w.visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC or (if (itf) Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT else Opcodes.ACC_SUPER),
            path, null, "java/lang/Object", null)
        if (!itf) w.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).run {
            visitCode(); visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(Opcodes.RETURN); visitMaxs(0, 0); visitEnd()
        }
        w.visitEnd()
        return w.toByteArray()
    }
}
