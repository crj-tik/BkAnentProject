import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.rocketmq.client.consumer.DefaultMQPullConsumer;
import org.apache.rocketmq.client.consumer.PullResult;
import org.apache.rocketmq.client.consumer.PullStatus;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;

class RocketMqR01Smoke {
    private static final String TOPIC = "bk_rag_r01_dev_test";

    public static void main(String[] args) throws Exception {
        // 限定本机开发入口和固定测试资源，避免误操作其他集群或消费组。
        if (args.length != 1 || !("rocketmq-namesrv:9876".equals(args[0]) || "127.0.0.1:9876".equals(args[0]))) {
            throw new IllegalArgumentException("Expected the r01 container or host NameServer endpoint");
        }
        String marker = "r01-" + UUID.randomUUID();
        byte[] body = marker.getBytes(StandardCharsets.UTF_8);
        DefaultMQProducer producer = new DefaultMQProducer("bk_rag_r01_dev_test_pg");
        DefaultMQPullConsumer consumer = new DefaultMQPullConsumer("bk_rag_r01_dev_test_cg");
        producer.setNamesrvAddr(args[0]);
        consumer.setNamesrvAddr(args[0]);
        producer.setInstanceName("send-" + marker);
        consumer.setInstanceName("pull-" + marker);
        producer.setRetryTimesWhenSendFailed(0);
        try {
            producer.start();
            consumer.start();
            SendResult sent = producer.send(new Message(TOPIC, "smoke", marker, body));
            if (sent.getSendStatus() != SendStatus.SEND_OK) {
                throw new IllegalStateException("Send not acknowledged: " + sent);
            }
            MessageQueue queue = sent.getMessageQueue();
            long offset = sent.getQueueOffset();
            System.out.printf("SEND_OK namesrv=%s topic=%s broker=%s queue=%d offset=%d id=%s marker=%s%n",
                    args[0], TOPIC, queue.getBrokerName(), queue.getQueueId(), offset, sent.getMsgId(), marker);
            // 按本次回执位点拉取一条，不推进共享测试组位点，也不会把历史消息误判为成功。
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            do {
                PullResult pull = consumer.pull(queue, "*", offset, 1, 3000);
                if (pull.getPullStatus() == PullStatus.FOUND) {
                    MessageExt msg = pull.getMsgFoundList().get(0);
                    if (msg.getQueueOffset() != offset || !marker.equals(msg.getKeys()) || !Arrays.equals(body, msg.getBody())) {
                        throw new IllegalStateException("Returned offset, key or body differs");
                    }
                    System.out.printf("CONSUME_MATCH group=%s queue=%d offset=%d received=%s%n",
                            consumer.getConsumerGroup(), msg.getQueueId(), msg.getQueueOffset(),
                            new String(msg.getBody(), StandardCharsets.UTF_8));
                    return;
                }
                Thread.sleep(200);
            } while (System.nanoTime() < deadline);
            throw new IllegalStateException("No matching message before deadline");
        } finally {
            consumer.shutdown();
            producer.shutdown();
        }
    }
}
