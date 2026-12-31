package r01.meter;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.Map;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.AdviceAdapter;

/** 只在候选 JVM 启动时使用。按类和方法白名单计数，不改业务参数、异常、返回值或重试决策。 */
public final class MeterAgent implements ClassFileTransformer {
    private static final String SINK = "r01/meter/Probe";
    private static final String RAG = "com/bkanent/rag/";
    private static final String DB = "com/mysql/cj/";
    private static final String DUBBO = "org/apache/dubbo/";
    private static final Map<String, Map<String,String>> HOOKS = Map.ofEntries(
        Map.entry(DB + "NativeSession", Map.of("execSQL", "SQL")),
        Map.entry(DB + "protocol/a/NativeProtocol", Map.of("sendCommand", "MYSQL_CMD")),
        Map.entry(DB + "protocol/a/SimplePacketSender", Map.of("send", "MYSQL_SEND")),
        Map.entry(DUBBO + "rpc/cluster/support/AbstractClusterInvoker", Map.of("invoke", "RPC_LOGICAL")),
        Map.entry(DUBBO + "rpc/protocol/dubbo/DubboInvoker", Map.of("doInvoke", "RPC_ATTEMPT")),
        Map.entry(DUBBO + "rpc/proxy/AbstractProxyInvoker", Map.of("invoke", "RPC_PROVIDER")),
        Map.entry(DUBBO + "rpc/protocol/dubbo/DubboCodec", Map.of("decodeBody", "RPC_DECODE")),
        Map.entry(DUBBO + "remoting/exchange/codec/ExchangeCodec", Map.of("encodeRequest", "RPC_ENCODE")),
        Map.entry(RAG + "retrieval/RagRetrievalService", Map.of("submit", "QUEUED", "original", "RETRIEVAL")),
        Map.entry(RAG + "storage/ElasticsearchProjectionStore", Map.of("search", "ES_SEARCH")),
        Map.entry(RAG + "storage/SpringAiMilvusDocumentStore", Map.of("search", "MV_SEARCH")),
        Map.entry(RAG + "index/JdbcRagIndexRepository", Map.of("visibility", "LEDGER", "visibleRows", "LEDGER_BATCH")),
        Map.entry(RAG + "rpc/RagRetrievalRpcServiceImpl", Map.of("search", "RAG_RPC")),
        Map.entry(RAG + "rpc/MemoryRagRetrievalRpcServiceImpl", Map.of("search", "MEMORY_RPC")),
        Map.entry("com/bkanent/agent/controller/AgentController", Map.of("listingRag", "AGENT_QUERY")),
        Map.entry("com/bkanent/agent/controller/FilteredListingController", Map.of("query", "AGENT_FILTERED")),
        Map.entry("com/bkanent/listing/rag/ListingRagFacade", Map.of("search", "LISTING_QUERY", "latest", "DOMAIN")),
        Map.entry("io/milvus/client/MilvusServiceClient", Map.of("retry", "MV_LOGICAL")),
        Map.entry("io/milvus/client/AbstractMilvusGrpcClient", Map.of("search", "MV_CALL")),
        Map.entry("io/grpc/internal/ClientCallImpl", Map.of("start", "GRPC_CALL")),
        Map.entry("io/grpc/internal/RetriableStream", Map.of("createSubstream", "GRPC_STREAM")),
        Map.entry("org/apache/hc/client5/http/impl/classic/InternalHttpClient", Map.of("doExecute", "HTTP_CALL")),
        Map.entry("org/apache/hc/client5/http/impl/classic/MainClientExec", Map.of("execute", "HTTP_ATTEMPT")),
        Map.entry("org/apache/hc/client5/http/impl/io/PoolingHttpClientConnectionManager$1", Map.of("get", "HTTP_LEASE")),
        Map.entry("org/elasticsearch/client/RestClient", Map.of("performRequestAsync", "ES_CLIENT")),
        Map.entry("org/springframework/retry/support/RetryTemplate", Map.of("doExecute", "SPRING_RETRY")),
        Map.entry("com/zaxxer/hikari/pool/HikariPool", Map.of("getConnection", "DB_LEASE"))
    );

    public static void premain(String args, Instrumentation instrumentation) throws Exception {
        Probe.boot(args);
        instrumentation.addTransformer(new MeterAgent(), false);
    }

    @Override public byte[] transform(ClassLoader loader, String name, Class<?> prior, ProtectionDomain domain, byte[] bytes) {
        if (name == null || !HOOKS.containsKey(name)) return null;
        try {
            ClassReader reader = new ClassReader(bytes);
            ClassWriter out = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            reader.accept(new ClassVisitor(Opcodes.ASM9, out) {
                @Override public MethodVisitor visitMethod(int access, String method, String desc, String sig, String[] exceptions) {
                    MethodVisitor mv = super.visitMethod(access, method, desc, sig, exceptions);
                    if ((access & (Opcodes.ACC_BRIDGE | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) return mv;
                    String key = HOOKS.get(name).get(method);
                    if (name.endsWith("/RagRetrievalService") && method.startsWith("lambda$submit$")) key = "WORK";
                    if (key == null || ("DB_LEASE".equals(key) && !desc.startsWith("(J)"))) return mv;
                    Probe.hooked(key);
                    return new Watch(mv, access, method, desc, key);
                }
            }, ClassReader.EXPAND_FRAMES);
            return out.toByteArray();
        } catch (Throwable e) {
            Probe.bad(name);
            return null;
        }
    }

    private static final class Watch extends AdviceAdapter {
        private final String key;
        private final Label start = new Label(), end = new Label();
        Watch(MethodVisitor mv, int access, String method, String desc, String key) {
            super(ASM9, mv, access, method, desc);
            this.key = key;
        }
        private void emit(String method, String desc) {
            super.visitMethodInsn(INVOKESTATIC, SINK, method, desc, false);
        }
        private void tag(String operation) {
            push(operation);
            emit("tick", "(Ljava/lang/String;)V");
        }
        private void port() {
            loadArg(0);
            super.visitMethodInsn(INVOKEINTERFACE, DUBBO + "remoting/Channel", "getLocalAddress",
                    "()Ljava/net/InetSocketAddress;", true);
            loadArg(0);
            super.visitMethodInsn(INVOKEINTERFACE, DUBBO + "remoting/Channel", "getRemoteAddress",
                    "()Ljava/net/InetSocketAddress;", true);
        }
        @Override protected void onMethodEnter() {
            if (key.equals("RAG_RPC")) {
                loadArg(0);
                emit("request", "(Ljava/lang/Object;)V");
                mark(start);
                return;
            }
            if (key.equals("HTTP_ATTEMPT")) emit("requireGuard", "()V");
            push(key);
            if (key.equals("QUEUED") || key.equals("WORK")) {
                loadArg(key.equals("WORK") ? 2 : 0);
                loadArg(key.equals("WORK") ? 0 : 1);
                emit("stage", "(Ljava/lang/String;Ljava/lang/Enum;J)V");
            } else {
                if (key.equals("MYSQL_SEND")) { loadArg(1); cast(Type.INT_TYPE, Type.LONG_TYPE); }
                else if (key.equals("GRPC_STREAM")) { loadArg(0); cast(Type.INT_TYPE, Type.LONG_TYPE); }
                else push(0L);
                emit("enter", "(Ljava/lang/String;J)V");
            }
            if (key.equals("RPC_DECODE")) {
                loadArg(2);
                port();
                emit("frame", "([BLjava/net/InetSocketAddress;Ljava/net/InetSocketAddress;)V");
            }
            if (key.equals("RPC_ENCODE")) {
                loadArg(2);
                super.visitMethodInsn(INVOKEVIRTUAL, DUBBO + "remoting/exchange/Request", "getId", "()J", false);
                loadArg(2);
                super.visitMethodInsn(INVOKEVIRTUAL, DUBBO + "remoting/exchange/Request", "isEvent", "()Z", false);
                port();
                emit("send", "(JZLjava/net/InetSocketAddress;Ljava/net/InetSocketAddress;)V");
            }
            mark(start);
        }
        @Override public void visitMethodInsn(int opcode, String owner, String method, String desc, boolean itf) {
            if (owner.equals("java/util/concurrent/Callable") && method.equals("call")) {
                if (key.equals("WORK")) tag("APP_ATTEMPT");
                if (key.equals("MV_LOGICAL")) tag("MV_ATTEMPT");
            }
            if (key.equals("SPRING_RETRY") && method.equals("doWithRetry")) tag("SPRING_ATTEMPT");
            super.visitMethodInsn(opcode, owner, method, desc, itf);
        }
        private void finish(boolean failed) {
            push(key);
            push(failed);
            emit("exit", "(Ljava/lang/String;Z)V");
        }
        @Override protected void onMethodExit(int opcode) {
            if (opcode == ARETURN && (key.equals("ES_SEARCH") || key.equals("MV_SEARCH"))) {
                dup();
                push(key);
                emit("received", "(Ljava/util/List;Ljava/lang/String;)V");
            }
            if (opcode != ATHROW) finish(false);
        }
        @Override public void visitMaxs(int maxStack, int maxLocals) {
            // 对异常路径只做结算，保留原业务处理器优先级并原样抛回。
            mark(end);
            visitTryCatchBlock(start, end, end, null);
            super.visitFrame(F_NEW, 0, new Object[0], 1, new Object[]{"java/lang/Throwable"});
            finish(true);
            super.visitInsn(ATHROW);
            super.visitMaxs(maxStack, maxLocals);
        }
    }
}
