package t19;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.serialize.Fastjson2ConstructorSerialization;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BiFunction;

/** 两端分别编译，跨类加载器只交付接口方法名和字节。每一端都用自己的契约和编解码器。 */
public final class Wire implements BiFunction<String, byte[][], byte[][]> {
    private final Map<String, Handler> routes = new HashMap<>();
    private record Handler(Object target, Method method) { }

    public <T> void bind(Class<T> contract, T provider) {
        for (var method : contract.getMethods()) {
            if (routes.putIfAbsent(key(method), new Handler(provider, method)) != null) {
                throw new AssertionError("重复方法 " + key(method));
            }
        }
    }

    private static String key(Method method) {
        // 参数或返回类型发生变化时直接拒绝，避免形状相似的 JSON 让不兼容签名通过。
        return method.getDeclaringClass().getName() + "." + method.getName()
                + MethodType.methodType(method.getReturnType(), method.getParameterTypes()).descriptorString();
    }

    public static <T> T client(Class<T> contract, BiFunction<String, byte[][], byte[][]> peer) {
        return contract.cast(Proxy.newProxyInstance(contract.getClassLoader(), new Class<?>[]{contract},
                (self, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (method.getName()) {
                            case "toString" -> contract.getSimpleName();
                            case "hashCode" -> System.identityHashCode(self);
                            case "equals" -> self == args[0];
                            default -> throw new AssertionError();
                        };
                    }
                    byte[][] body = new byte[args.length][];
                    for (int i = 0; i < args.length; i++) body[i] = encode(args[i]);
                    byte[][] reply = peer.apply(key(method), body);
                    if (reply[1] != null) throw new RagException(RagErrorCode.valueOf(
                            new String(reply[1], StandardCharsets.US_ASCII)));
                    return decode(reply[0], method.getReturnType());
                }));
    }

    @Override public byte[][] apply(String operation, byte[][] body) {
        var original = Thread.currentThread().getContextClassLoader();
        try {
            Thread.currentThread().setContextClassLoader(Wire.class.getClassLoader());
            var route = routes.get(operation);
            if (route == null || body.length != route.method().getParameterCount()) throw new AssertionError(operation);
            var types = route.method().getParameterTypes();
            var args = new Object[types.length];
            for (int i = 0; i < types.length; i++) args[i] = decode(body[i], types[i]);
            return new byte[][]{encode(route.method().invoke(route.target(), args)), null};
        } catch (InvocationTargetException e) {
            // 本地适配器只传递公开错误码，不把服务异常对象或凭据信息带过边界。
            if (e.getCause() instanceof RagException failure) {
                return new byte[][]{null, failure.code().name().getBytes(StandardCharsets.US_ASCII)};
            }
            throw new AssertionError(operation, e.getCause());
        } catch (Exception e) {
            throw new AssertionError(operation, e);
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    private static byte[] encode(Object value) throws Exception {
        if (value == null) return null;
        var buffer = new ByteArrayOutputStream();
        var out = new Fastjson2ConstructorSerialization().serialize(null, buffer);
        out.writeObject(value);
        out.flushBuffer();
        return buffer.toByteArray();
    }

    private static Object decode(byte[] body, Class<?> type) throws Exception {
        if (body == null) return null;
        var in = new Fastjson2ConstructorSerialization().deserialize(null, new ByteArrayInputStream(body));
        return type.cast(in.readObject(type));
    }
}
