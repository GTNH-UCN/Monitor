package dev.ruikoto.gtnhmonitor.gt;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Modifier;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** 只探测配方方法的声明位置，不调用机器的加工逻辑。 */
final class RecipeMethod {

    private RecipeMethod() {}

    static String classify(Class<?> type, Class<?> base, String name, MethodType signature,
        BooleanSupplier usesProcessingLogic, Consumer<Throwable> onFailure) {
        try {
            Class<?> owner = declaringClass(type, name, signature);
            return owner == base && usesProcessingLogic.getAsBoolean() ? "standard_when_committed" : "custom_partial";
        } catch (NoSuchMethodException | IllegalAccessException | LinkageError error) {
            onFailure.accept(error);
            return "unknown";
        }
    }

    static Class<?> declaringClass(Class<?> type, String name, MethodType signature)
        throws NoSuchMethodException, IllegalAccessException {
        // getMethod 会解析无关的渲染方法签名，在专用服上可能触发客户端类加载。
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        try {
            return lookup.revealDirect(lookup.findVirtual(type, name, signature)).getDeclaringClass();
        } catch (IllegalAccessException error) {
            if (Modifier.isPublic(type.getModifiers())) throw error;
            // 非公开实现类仍可能继承公开方法。只查询声明位置，无需放宽访问权限。
            return type.getMethod(name, signature.parameterArray()).getDeclaringClass();
        }
    }
}
