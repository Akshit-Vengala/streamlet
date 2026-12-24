package cloudstream.desktop.loader

import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

/** An extension calling Android API the app lacks must load and run; what the app has must still be called. */
class PluginClassLoaderTest {
    private fun cls(name: String, itf: Array<String>? = null, sup: String = "java/lang/Object", body: ClassWriter.() -> Unit) = ClassWriter(ClassWriter.COMPUTE_MAXS).run {
        visit(V1_6, ACC_PUBLIC or ACC_SUPER, name, null, sup, itf); body(); visitEnd(); toByteArray()
    }
    private fun ClassWriter.method(name: String, desc: String, access: Int = ACC_PUBLIC or ACC_STATIC, code: MethodVisitor.() -> Unit) =
        visitMethod(access, name, desc, null, null).run { visitCode(); code(); visitMaxs(0, 0); visitEnd() }
    private fun ClassWriter.ctor(sup: String = "java/lang/Object") = method("<init>", "()V", ACC_PUBLIC) {
        visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, sup, "<init>", "()V", false); visitInsn(RETURN)
    }

    /** The app: android.x.Pm has only has(String) = true. */
    private val app = object : ClassLoader(javaClass.classLoader) {
        override fun findClass(name: String): Class<*> {
            if (name != "android.x.Pm") throw ClassNotFoundException(name)
            val b = cls("android/x/Pm") {
                ctor()
                method("has", "(Ljava/lang/String;)Z", ACC_PUBLIC) { visitInsn(ICONST_1); visitInsn(IRETURN) }
            }
            return defineClass(name, b, 0, b.size)
        }
    }

    private fun run(method: String, code: MethodVisitor.() -> Unit, desc: String, itf: Array<String>? = null): Any? {
        val jar = File(Files.createTempDirectory("cs-test").toFile(), "p.jar")
        ZipOutputStream(jar.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("p/P.class")); z.write(cls("p/P", itf) { ctor(); method(method, desc, code = code) }); z.closeEntry()
        }
        try {
            return PluginClassLoader(jar, app, app).use { cl -> Class.forName("p.P", true, cl).getMethod(method).invoke(null) }
        } finally { assertTrue(jar.delete(), "the jar is not held open after close") }
    }
    private fun MethodVisitor.newPm() { visitTypeInsn(NEW, "android/x/Pm"); visitInsn(DUP); visitMethodInsn(INVOKESPECIAL, "android/x/Pm", "<init>", "()V", false) }

    @Test fun `a member the app has is really called`() = assertEquals(true, run("m", {
        newPm(); visitLdcInsn("f"); visitMethodInsn(INVOKEVIRTUAL, "android/x/Pm", "has", "(Ljava/lang/String;)Z", false); visitInsn(IRETURN)
    }, "()Z"))

    @Test fun `a missing method returns the default, wide arguments included`() = assertEquals(false, run("m", {
        newPm(); visitLdcInsn("f"); visitLdcInsn(5L); visitInsn(ICONST_1)
        visitMethodInsn(INVOKEVIRTUAL, "android/x/Pm", "hasNew", "(Ljava/lang/String;JI)Z", false); visitInsn(IRETURN)
    }, "()Z"))

    @Test fun `missing builder calls keep the object, missing constructors fall back`() = assertEquals(true, run("m", {
        visitTypeInsn(NEW, "android/x/Pm"); visitInsn(DUP); visitLdcInsn(1.0)
        visitMethodInsn(INVOKESPECIAL, "android/x/Pm", "<init>", "(D)V", false)
        visitInsn(ICONST_1); visitMethodInsn(INVOKEVIRTUAL, "android/x/Pm", "setX", "(I)Landroid/x/Pm;", false)
        visitLdcInsn("f"); visitMethodInsn(INVOKEVIRTUAL, "android/x/Pm", "has", "(Ljava/lang/String;)Z", false); visitInsn(IRETURN)
    }, "()Z"))

    @Test fun `missing classes, interfaces, static calls and fields`() = assertEquals(0L, run("m", {
        visitTypeInsn(NEW, "androidx/y/New"); visitInsn(DUP); visitLdcInsn("a")
        visitMethodInsn(INVOKESPECIAL, "androidx/y/New", "<init>", "(Ljava/lang/String;)V", false)
        visitInsn(ICONST_1); visitFieldInsn(PUTFIELD, "androidx/y/New", "n", "I")
        visitLdcInsn(2L); visitMethodInsn(INVOKESTATIC, "androidx/y/New", "go", "(J)V", false)
        visitFieldInsn(GETSTATIC, "androidx/y/New", "T", "J"); visitInsn(LRETURN)
    }, "()J", itf = arrayOf("androidx/y/Listener")))

    @Test fun `missing text is empty, not null`() = assertEquals("", run("m", {
        visitFieldInsn(GETSTATIC, "android/x/Pm", "HARDWARE", "Ljava/lang/String;"); visitInsn(ARETURN)
    }, "()Ljava/lang/String;"))

    @Test fun `only Android is covered up, other missing API still fails`() {
        val e = assertFails { run("m", { visitMethodInsn(INVOKESTATIC, "com/lagradost/Nope", "x", "()V", false); visitInsn(RETURN) }, "()V") }
        assertTrue(e.cause is NoClassDefFoundError, "$e / ${e.cause}")
    }
}
