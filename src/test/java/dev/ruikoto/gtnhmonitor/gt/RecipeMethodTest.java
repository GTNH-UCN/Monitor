package dev.ruikoto.gtnhmonitor.gt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

public class RecipeMethodTest {

    public static class Base {
        public int checkRecipe(boolean custom) { throw new AssertionError(); }
        public Object checkProcessing() { throw new AssertionError(); }
    }

    public static class ClientRenderer {}

    public static class Controller extends Base {
        public void render(ClientRenderer renderer) {}
        @Override
        public int checkRecipe(boolean custom) { throw new AssertionError(); }
    }

    private static final MethodType PROCESSING = MethodType.methodType(Object.class);

    @Test
    void resolvesOnlyTheRequestedSignatureOnDedicatedServer() throws Exception {
        Class<?> type = isolated(Controller.class);
        assertThrows(NoClassDefFoundError.class, () -> type.getMethod("checkProcessing"));
        assertEquals("standard_when_committed", RecipeMethod.classify(type, Base.class, "checkProcessing",
            PROCESSING, () -> true, error -> fail(error)));
        assertEquals("custom_partial", RecipeMethod.classify(type, Base.class, "checkProcessing",
            PROCESSING, () -> false, error -> fail(error)));
        assertEquals("custom_partial", RecipeMethod.classify(type, Base.class, "checkRecipe",
            MethodType.methodType(int.class, boolean.class), () -> fail("自定义路径不应读取处理器"), error -> fail(error)));
    }

    @Test
    void isolatesProcessorLinkageErrorsButPropagatesProgrammingErrors() {
        List<Throwable> failures = new ArrayList<>();
        LinkageError missing = new NoClassDefFoundError("MissingProcessor");
        assertEquals("unknown", RecipeMethod.classify(Base.class, Base.class, "checkProcessing",
            PROCESSING, () -> { throw missing; }, failures::add));
        assertThrows(IllegalStateException.class, () -> RecipeMethod.classify(Base.class, Base.class,
            "checkProcessing", PROCESSING, () -> { throw new IllegalStateException(); }, failures::add));
        assertEquals(1, failures.size());
        assertEquals(missing, failures.get(0));
    }

    @Test
    void isolatesFailuresAndSupportsNonPublicImplementations() throws Exception {
        List<Throwable> failures = new ArrayList<>();
        assertEquals("unknown", RecipeMethod.classify(Base.class, Base.class, "missing",
            PROCESSING, () -> true, failures::add));
        assertEquals("unknown", RecipeMethod.classify(isolated(HiddenRenderingMachine.class), Base.class,
            "checkProcessing", PROCESSING, () -> true, failures::add));
        assertEquals("standard_when_committed", RecipeMethod.classify(isolated(HiddenMachine.class), Base.class,
            "checkProcessing", PROCESSING, () -> true, error -> fail(error)));
        assertEquals(2, failures.size());
        assertTrue(failures.get(0) instanceof NoSuchMethodException);
        assertTrue(failures.get(1) instanceof NoClassDefFoundError);
    }

    // 用独立加载器模拟专用服缺少渲染类，以及其他模组的包级可见控制器。
    private static Class<?> isolated(Class<?> implementation) throws ClassNotFoundException {
        return new ClassLoader(RecipeMethodTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.equals(ClientRenderer.class.getName())) throw new ClassNotFoundException(name);
                if (!name.equals(implementation.getName()) && !name.equals(Controller.class.getName())) {
                    return super.loadClass(name, resolve);
                }
                try (InputStream in = getResourceAsStream(name.replace('.', '/') + ".class")) {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    byte[] buffer = new byte[4096];
                    int size;
                    while ((size = in.read(buffer)) != -1) bytes.write(buffer, 0, size);
                    return defineClass(name, bytes.toByteArray(), 0, bytes.size());
                } catch (IOException error) {
                    throw new ClassNotFoundException(name, error);
                }
            }
        }.loadClass(implementation.getName());
    }
}

class HiddenMachine extends RecipeMethodTest.Base {}

class HiddenRenderingMachine extends RecipeMethodTest.Controller {}
