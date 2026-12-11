import com.alibaba.fastjson2.JSON;
import org.apache.rocketmq.client.consumer.DefaultMQPullConsumer;
import org.apache.rocketmq.client.consumer.PullStatus;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.common.message.MessageQueue;
import org.apache.rocketmq.remoting.protocol.ResponseCode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

class MarketingMqRecoveryProbe {
    private static final String UUID_TEXT = "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}";

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !args[0].matches("127[.]0[.]0[.]1:[0-9]{4,5}")
                || !args[1].matches("bk-marketing-publication-it-[A-Za-z0-9_-]{1,65}")) {
            throw new IllegalArgumentException("仅支持隔离回环和专用测试主题");
        }
        var consumer = new DefaultMQPullConsumer("mq-cold-read-" + UUID.randomUUID());
        consumer.setNamesrvAddr(args[0]);
        consumer.setVipChannelEnabled(false);
        consumer.setBrokerSuspendMaxTimeMillis(1000);
        consumer.setConsumerTimeoutMillisWhenSuspend(3000);
        consumer.start();
        try {
            var queues = awaitTopicRoute(consumer, args[1]);
            require(queues.size() == 1, "测试主题应只有一条队列");
            var queue = queues.iterator().next();
            long from = consumer.minOffset(queue);
            long to = consumer.maxOffset(queue);
            require(from == 0 && to == 1, "测试主题必须从零开始且仅有一条消息");
            // 从固定物理队列读，不订阅、不提交消费位点，也不启动业务消费者。
            var pull = consumer.pull(queue, "*", from, 2, 3000);
            require(pull.getPullStatus() == PullStatus.FOUND && pull.getMsgFoundList().size() == 1
                    && pull.getNextBeginOffset() == to, "未按原位点读回唯一消息");
            var message = pull.getMsgFoundList().get(0);
            var parsed = JSON.parseObject(new String(message.getBody(), StandardCharsets.UTF_8));
            String key = parsed.getString("messageKey");
            String receipt = parsed.getString("receiptId");
            require(key != null && key.matches(UUID_TEXT) && key.equals(message.getKeys())
                    && receipt != null && receipt.matches(UUID_TEXT)
                    && "MARKETING_PUBLICATION_REQUESTED".equals(parsed.getString("type"))
                    && args[1].equals(message.getTopic()) && message.getQueueOffset() == from
                    && message.getQueueId() == queue.getQueueId() && consumer.maxOffset(queue) == to,
                    "原消息键、回执或队列定位不一致");
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(message.getBody()));
            System.out.printf("MQ_COLD_SNAPSHOT topic=%s queue=%d min=%d max=%d offset=%d key=%s receipt=%s sha256=%s%n",
                    args[1], queue.getQueueId(), from, to, message.getQueueOffset(), key, receipt, sha);
        } finally {
            consumer.shutdown();
        }
    }

    private static Set<MessageQueue> awaitTopicRoute(DefaultMQPullConsumer consumer, String topic) throws Exception {
        var started = System.nanoTime();
        long budget = Duration.ofSeconds(45).toNanos();
        for (;;) {
            try {
                return consumer.fetchSubscribeMessageQueues(topic);
            } catch (MQClientException missing) {
                // Broker 启动后路由可能尚未重新注册；只等明确缺路由，不重建主题、不补投。
                if (!topicNotReady(missing) || System.nanoTime() - started >= budget) throw missing;
                Thread.sleep(1000);
            }
        }
    }

    private static boolean topicNotReady(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof MQClientException mq && mq.getResponseCode() == ResponseCode.TOPIC_NOT_EXIST) return true;
        }
        return false;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
