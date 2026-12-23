import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.apache.rocketmq.client.consumer.DefaultMQPullConsumer;
import org.apache.rocketmq.client.consumer.PullStatus;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.common.message.MessageQueue;
import org.apache.rocketmq.remoting.protocol.ResponseCode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

class MarketingMqRecoveryProbe {
    private static final String UUID_TEXT = "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}";

    public static void main(String[] args) throws Exception {
        boolean physicalProof = args.length == 5 && "--onsale-proof".equals(args[2]);
        boolean onsale = physicalProof || args.length == 4 && "--onsale".equals(args[2]);
        boolean applicationV2 = args.length == 4 && "--application-v2-queue".equals(args[2]);
        boolean sameHouse = args.length == 5 && "--same-house".equals(args[2]);
        boolean handoffV2 = args.length == 4 && "--application-v2-handoff".equals(args[2]);
        if ((args.length != 2 && args.length != 3 && !onsale && !sameHouse && !applicationV2 && !handoffV2) || !args[0].matches("127[.]0[.]0[.]1:[0-9]{4,5}")
                || !args[1].matches("bk-marketing-publication-it-[A-Za-z0-9_-]{1,65}")) {
            throw new IllegalArgumentException("仅支持隔离回环和专用测试主题");
        }
        boolean empty = args.length == 3 && "--empty".equals(args[2]);
        boolean packagedCase = args.length == 3 && !empty;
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
            if (empty) {
                require(from == 0 && to == 0, "首发前专用主题必须为空");
                System.out.println("PACKAGED_CASE_MQ_EMPTY_OK");
                return;
            }
            if (handoffV2) {
                require(from==0 && to==2,"独占交接主题必须只有确切已入队和丢落账 ACK 两条物理消息");
                var record=JSON.parseObject(Files.readString(Path.of(args[3])));
                String enqueued=verifyV2Application(consumer,queue,args[1],0,record.getJSONObject("enqueued"),true,false,2);
                String unresolved=verifyV2Application(consumer,queue,args[1],1,record.getJSONObject("claimed"),false,false,2);
                Set<String> known=Set.of(enqueued,unresolved);
                require(consumer.maxOffset(queue)==to
                    && !known.contains(record.getJSONObject("unknown").getJSONObject("receipt").getString("messageKey"))
                    && !known.contains(record.getJSONObject("notSent").getJSONObject("receipt").getString("messageKey"))
                    && !record.getJSONObject("unqueued").containsKey("receipt"),"未发、运输错误和未领取原件均不能变成物理消息");
                System.out.println("HR_V2_PUBLICATION_NATIVE_TWO_PHYSICAL_ORIGINAL_BROKER_MESSAGES_NO_DUPLICATE_OK");
                return;
            }
            if (applicationV2) {
                require(from == 0 && to == 3, "6.4 独占主题只允许三条确切实际投递");
                var record = JSON.parseObject(Files.readString(Path.of(args[3])));
                String first = verifyV2Application(consumer,queue,args[1],0,record.getJSONObject("enqueued"),true);
                String second = verifyV2Application(consumer,queue,args[1],1,record.getJSONObject("freshRetry"),true);
                String third = verifyV2Application(consumer,queue,args[1],2,record.getJSONObject("unknown"),false);
                require(Set.of(first,second,third).size()==3 && consumer.maxOffset(queue)==to
                        && !Set.of(first,second,third).contains(record.getJSONObject("notSent").getJSONObject("receipt").getString("messageKey")),
                        "不得缺失、混合或重复原消息；真实未发原键不能出现在 Broker");
                System.out.println("PUBLICATION_V2_QUEUE_BROKER_THREE_PHYSICAL_MESSAGES_AND_NO_NOT_SENT_KEY_OK");
                return;
            }
            if (sameHouse) {
                require(from == 0 && to == 2, "同房联验必须一条在售、一条成交，不能漏发或重复");
                var sale = JSON.parseObject(Files.readString(Path.of(args[3])));
                var trade = JSON.parseObject(Files.readString(Path.of(args[4])));
                var first = readAt(consumer, queue, 0);
                var second = readAt(consumer, queue, 1);
                var saleBody = JSON.parseObject(new String(first.getBody(), StandardCharsets.UTF_8));
                var tradeBody = JSON.parseObject(new String(second.getBody(), StandardCharsets.UTF_8));
                verifyOnSale(args[1], queue, 0, first, saleBody, sale);
                var caseAck = trade.getJSONObject("queueReceipt");
                verifySingleCase(args[1], queue, 1, second, tradeBody, trade, caseAck);
                require(!first.getKeys().equals(second.getKeys()) && consumer.maxOffset(queue) == to,
                        "在售与成交不能共用键或重复入队");
                printSnapshot(args[1], queue, from, to, first, first.getKeys(), saleBody.getString("receiptId"));
                printSnapshot(args[1], queue, from, to, second, second.getKeys(), tradeBody.getString("receiptId"));
                System.out.println("PACKAGED_SAME_HOUSE_TWO_EXACT_MESSAGES_OK");
                System.out.println("PACKAGED_CASE_MQ_RECEIPT_READBACK_OK");
                return;
            }
            var expected = packagedCase ? JSON.parseObject(Files.readString(Path.of(args[2]))) : null;
            var group = expected == null ? null : expected.getJSONObject("groupQueue");
            var independent = expected == null ? null : expected.getJSONObject("groupLossSecond");
            var restored = expected == null ? null : expected.getJSONObject("restorePending");
            if (restored != null && restored.getJSONObject("queueReceipt") != null) {
                require(group == null && independent == null && from == 0 && to == 2,
                        "回切演习必须只含原消息和新确认消息");
                for (long offset = 0; offset < to; offset++) {
                    var record = offset == 0 ? expected : restored;
                    var item = readAt(consumer, queue, offset);
                    var payload = JSON.parseObject(new String(item.getBody(), StandardCharsets.UTF_8));
                    var ack = record.getJSONObject("queueReceipt");
                    verifySingleCase(args[1], queue, offset, item, payload, record, ack);
                    printSnapshot(args[1], queue, from, to, item, ack.getString("queueMessageKey"), ack.getString("receiptId"));
                }
                require(!expected.getJSONObject("queueReceipt").getString("queueMessageKey")
                        .equals(restored.getJSONObject("queueReceipt").getString("queueMessageKey"))
                        && consumer.maxOffset(queue) == to, "原新消息不能共用键或重复入队");
                System.out.println("PACKAGED_ROLLBACK_MQ_TWO_EXACT_MESSAGES_OK");
                System.out.println("PACKAGED_CASE_MQ_RECEIPT_READBACK_OK");
                return;
            }
            require(from == 0 && to == 1 + (group == null ? 0 : 1) + (independent == null ? 0 : 1),
                    "独占主题物理计数不符，可能漏发或重复");
            if (group != null) {
                verifyGroup(consumer, queue, args[1], from, to, from, group);
                System.out.println("PACKAGED_CASE_GROUP_MQ_RECEIPT_READBACK_OK");
            }
            if (independent != null) {
                verifyGroup(consumer, queue, args[1], from, to, from + 1, independent.getJSONObject("queue"));
                System.out.println("PACKAGED_CASE_GROUP_LOSS_SECOND_MQ_READBACK_OK");
            }
            long singleOffset = to - 1;
            var message = readAt(consumer, queue, singleOffset);
            var parsed = JSON.parseObject(new String(message.getBody(), StandardCharsets.UTF_8));
            String key = parsed.getString("messageKey");
            String receipt = parsed.getString("receiptId");
            require(key != null && key.matches(UUID_TEXT) && key.equals(message.getKeys())
                    && receipt != null && receipt.matches(UUID_TEXT)
                    && (packagedCase ? "MARKETING_CASE_PUBLICATION_REQUESTED" : "MARKETING_PUBLICATION_REQUESTED").equals(parsed.getString("type"))
                    && args[1].equals(message.getTopic()) && message.getQueueOffset() == singleOffset
                    && message.getQueueId() == queue.getQueueId() && consumer.maxOffset(queue) == to,
                    "原消息键、回执或队列定位不一致");
            if (packagedCase) {
                verifySingleCase(args[1], queue, singleOffset, message, parsed, expected, expected.getJSONObject("queueReceipt"));
                System.out.println("PACKAGED_CASE_MQ_RECEIPT_READBACK_OK");
            }
            if (onsale) {
                var verified = JSON.parseObject(Files.readString(Path.of(args[3])));
                verifyOnSale(args[1], queue, singleOffset, message, parsed, verified);
                if (physicalProof) {
                    // 实际 Broker 按物理偏移读取的原字节只交给同一私有隔离验收，不提交消费位点。
                    var record=new JSONObject();
                    record.put("topic",message.getTopic());
                    record.put("broker",queue.getBrokerName());
                    record.put("queue",message.getQueueId());
                    record.put("offset",message.getQueueOffset());
                    record.put("id",message.getMsgId());
                    record.put("key",message.getKeys());
                    record.put("tag",message.getTags());
                    record.put("bytes",java.util.Base64.getEncoder().encodeToString(message.getBody()));
                    Files.writeString(Path.of(args[4]),record.toJSONString(),java.nio.file.StandardOpenOption.CREATE_NEW);
                }
                System.out.println("PACKAGED_ONSALE_MQ_ONLY_ONE_MATCHED_MESSAGE_OK");
            }
            printSnapshot(args[1], queue, from, to, message, key, receipt);
        } finally {
            consumer.shutdown();
        }
    }

    private static String verifyV2Application(DefaultMQPullConsumer consumer,MessageQueue queue,String topic,long offset,
                                               JSONObject expected,boolean known) throws Exception {
        return verifyV2Application(consumer,queue,topic,offset,expected,known,true,3);
    }
    private static String verifyV2Application(DefaultMQPullConsumer consumer,MessageQueue queue,String topic,long offset,
                                               JSONObject expected,boolean known,boolean oldFixture,long max) throws Exception {
        var msg=readAt(consumer,queue,offset);
        var wire=JSON.parseObject(new String(msg.getBody(),StandardCharsets.UTF_8));
        var r=expected.getJSONObject("receipt");var app=expected.getJSONObject("application");
        String key=r.getString("messageKey"), receipt=r.getString("receiptId");
        var realAck=r.getJSONObject("brokerAck");
        require(wire.keySet().equals(Set.of("schemaVersion","type","messageKey","receiptId","applicationId",
                "applicationVersion","acceptedSha256","approvalId","companyId","departmentId","applicantUserId",
                "operatorUserId","targetId","targetVersion","channel","draft","source","images"))
                && wire.getIntValue("schemaVersion")==2 && "INTERNAL_V2_APPLICATION_REQUESTED".equals(wire.getString("type"))
                && wire.getString("type").equals(msg.getTags()) && topic.equals(msg.getTopic()) && msg.getQueueOffset()==offset
                && msg.getQueueId()==queue.getQueueId() && msg.getKeys().equals(key) && key.matches(UUID_TEXT)
                && key.equals(wire.getString("messageKey")) && receipt.equals(wire.getString("receiptId"))
                && app.getString("applicationId").equals(wire.getString("applicationId"))
                && app.getLongValue("applicationVersion")==wire.getLongValue("applicationVersion")
                && app.getJSONObject("draft").equals(wire.getJSONObject("draft"))
                && app.getJSONObject("targetEvidence").getLongValue("targetVersion")==wire.getLongValue("targetVersion")
                && app.getString("targetRef").equals(wire.getString("targetId"))
                && app.getString("channel").equals(wire.getString("channel"))
                && app.getString("applicantUserId").equals(wire.getString("applicantUserId"))
                && (oldFixture?"228":app.getJSONObject("targetEvidence").getString("confirmedBy")).equals(wire.getString("operatorUserId"))
                && (oldFixture?"892":app.getJSONObject("targetEvidence").getString("department")).equals(wire.getString("departmentId"))
                && "50".equals(wire.getString("companyId")) && !r.getBooleanValue("externalPublished")
                && (known?("ENQUEUED".equals(r.getString("status"))&&realAck!=null
                       && topic.equals(realAck.getString("topic"))&&queue.getBrokerName().equals(realAck.getString("broker"))
                       && msg.getQueueId()==realAck.getIntValue("queue")&&offset==realAck.getLongValue("offset")
                       && msg.getProperty(org.apache.rocketmq.common.message.MessageConst.PROPERTY_UNIQ_CLIENT_MESSAGE_ID_KEYIDX)
                              .equals(realAck.getString("id")))
                    :("QUEUE_OUTCOME_UNKNOWN".equals(r.getString("status"))&&realAck==null)),
                "原版本、部门、真实回执或 Broker 原键不一致");
        var src=app.getJSONObject("sourceEvidence");var observedSrc=wire.getJSONObject("source");
        require(src.getString("listingId").equals(observedSrc.getString("listingId"))
                && src.getString("version").equals(observedSrc.getString("listingVersion"))
                && src.getString("digest").equals(observedSrc.getString("contentHash")),"业务原锚漂移");
        var materials=app.getJSONArray("materials");var imgs=wire.getJSONArray("images");
        require(imgs.size()==materials.size()-1&&imgs.size()==(oldFixture&&offset==0?2:0),"不得丢件或添件");
        for(int i=0;i<imgs.size();i++){
            var image=imgs.getJSONObject(i);var authorized=materials.getJSONObject(i+1);
            require(image.keySet().equals(Set.of("assetId","version","contentHash","reviewedSha256"))
                    && image.getString("assetId").equals(authorized.getString("materialId"))
                    && image.getLongValue("version")==authorized.getLongValue("version")
                    && image.getString("contentHash").equals(authorized.getString("contentHash"))
                    && image.getString("reviewedSha256").matches("[a-f0-9]{64}"),"审核冻结图版或顺序不一致");
        }
        printSnapshot(topic,queue,0,max,msg,key,receipt);
        return key;
    }

    private static void verifyOnSale(String topic, MessageQueue queue, long offset,
                                     org.apache.rocketmq.common.message.MessageExt message,
                                     JSONObject parsed, JSONObject verified) {
        String key = parsed.getString("messageKey"), receipt = parsed.getString("receiptId");
        require(key != null && key.matches(UUID_TEXT) && key.equals(message.getKeys())
                && receipt != null && receipt.matches(UUID_TEXT)
                && "MARKETING_PUBLICATION_REQUESTED".equals(parsed.getString("type"))
                && topic.equals(message.getTopic()) && message.getQueueOffset() == offset
                && message.getQueueId() == queue.getQueueId(), "在售原键或队列定位不一致");
        var ack = verified.getJSONObject("receipt");
        var plan = verified.getJSONObject("plan");
        var ref = plan.getJSONObject("ref");
        var approved = plan.getJSONObject("approvedDraft");
        var draft = approved.getJSONObject("draft");
        var target = plan.getJSONObject("target");
        // 确切预览从审核 HTTP 读取，确切计划和回执从确认 API 取得；队列不可替换任一证据。
        require("PUBLICATION_REQUESTED".equals(message.getTags()) && "ENQUEUED".equals(ack.getString("status"))
                && "ROCKETMQ".equals(plan.getString("deliveryMode"))
                && key.equals(ack.getString("queueMessageKey")) && receipt.equals(ack.getString("receiptId"))
                && ref.equals(ack.getJSONObject("plan"))
                && ref.getString("planId").equals(parsed.getString("planId"))
                && ref.getLongValue("planVersion") == parsed.getLongValue("planVersion")
                && ref.getString("snapshotHash").equals(parsed.getString("snapshotHash"))
                && target.getString("departmentId").equals(parsed.getString("departmentId"))
                && target.getString("accountId").equals(parsed.getString("accountId"))
                && approved.getString("approvalId").equals(parsed.getString("approvalId"))
                && draft.getJSONObject("ref").equals(parsed.getJSONObject("draft"))
                && draft.getJSONArray("assetRefs").equals(parsed.getJSONArray("images"))
                && parsed.getJSONArray("reviewedImageSha256s").size() == 1
                && verified.getString("preview").equals(parsed.getJSONArray("reviewedImageSha256s").getString(0))
                && parsed.keySet().equals(Set.of("schemaVersion", "type", "messageKey", "receiptId", "departmentId",
                    "accountId", "bindingVersion", "planId", "planVersion", "snapshotHash", "approvalId",
                    "draft", "images", "reviewedImageSha256s")),
                "在售队列消息与当前审批图版、回执或计划不一致");
    }

    private static void verifySingleCase(String topic, MessageQueue queue, long offset,
                                         org.apache.rocketmq.common.message.MessageExt message,
                                         JSONObject parsed, JSONObject expected, JSONObject ack) {
        // Broker 原键、业务回执、独立终审和冻结包必须同时命中；回切后也按确切物理位置比对。
        String key = parsed.getString("messageKey"), receipt = parsed.getString("receiptId");
        var caseRef = parsed.getJSONObject("caseRef");
        require(ack != null && "ENQUEUED".equals(ack.getString("status")) && !ack.getBooleanValue("externalPublished")
                && key != null && key.matches(UUID_TEXT) && key.equals(message.getKeys())
                && receipt != null && receipt.matches(UUID_TEXT)
                && key.equals(ack.getString("queueMessageKey")) && receipt.equals(ack.getString("receiptId"))
                && "CASE_PUBLICATION_REQUESTED".equals(message.getTags())
                && "MARKETING_CASE_PUBLICATION_REQUESTED".equals(parsed.getString("type"))
                && topic.equals(message.getTopic()) && message.getQueueOffset() == offset && message.getQueueId() == queue.getQueueId()
                && expected.getString("decision").equals(parsed.getString("approvalId"))
                && expected.getString("draftId").equals(caseRef.getString("draftId"))
                && expected.getString("packetId").equals(caseRef.getString("packetId"))
                && expected.getString("previewSha256").equals(caseRef.getString("previewSha256"))
                && expected.getLongValue("revision") == caseRef.getLongValue("revision"), "Broker 与终审或回执不一致");
        var cleanImage = expected.getJSONObject("cleanImage");
        if (cleanImage != null) require(cleanImage.equals(parsed.getJSONObject("image")), "队列未引用独立复审的确切图");
        require(parsed.keySet().equals(Set.of("schemaVersion", "type", "messageKey", "receiptId", "departmentId",
                "accountId", "bindingVersion", "approvalId", "snapshotHash", "caseRef", "image")),
                "首版消息不得包含外部渠道凭据、客户资料或私有正文");
    }

    private static void verifyGroup(DefaultMQPullConsumer consumer, MessageQueue queue, String topic, long from, long to,
                                    long offset, com.alibaba.fastjson2.JSONObject group) throws Exception {
        var first = readAt(consumer, queue, offset);
        var payload = JSON.parseObject(new String(first.getBody(), StandardCharsets.UTF_8));
        var ack = group.getJSONObject("ack");
        require(payload.keySet().equals(Set.of("schemaVersion", "type", "messageKey", "receiptId", "departmentId",
                        "accountId", "bindingVersion", "approvalId", "snapshotHash", "groupRef", "images"))
                && payload.getIntValue("schemaVersion") == 1
                && "MARKETING_CASE_GROUP_PUBLICATION_REQUESTED".equals(payload.getString("type"))
                && "CASE_GROUP_PUBLICATION_REQUESTED".equals(first.getTags())
                && topic.equals(first.getTopic()) && first.getQueueOffset() == offset
                && queue.getQueueId() == first.getQueueId()
                && ack.getString("queueMessageKey").matches(UUID_TEXT)
                && ack.getString("queueMessageKey").equals(first.getKeys())
                && ack.getString("queueMessageKey").equals(payload.getString("messageKey"))
                && ack.getString("receiptId").equals(payload.getString("receiptId"))
                && group.getString("approvalId").equals(payload.getString("approvalId"))
                && group.getJSONObject("groupRef").equals(payload.getJSONObject("groupRef"))
                && group.getJSONArray("images").equals(payload.getJSONArray("images")), "双图原键、原终审、原冻结图序或消息边界不符");
        printSnapshot(topic, queue, from, to, first, ack.getString("queueMessageKey"), ack.getString("receiptId"));
    }

    private static void printSnapshot(String topic, MessageQueue queue, long from, long to,
                                      org.apache.rocketmq.common.message.MessageExt message, String key, String receipt)
            throws Exception {
        // 每条消息记录原始字节摘要，回退阶段不能只比较最后一条单图。
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(message.getBody()));
        System.out.printf("MQ_COLD_SNAPSHOT topic=%s queue=%d min=%d max=%d offset=%d key=%s receipt=%s sha256=%s%n",
                topic, queue.getQueueId(), from, to, message.getQueueOffset(), key, receipt, sha);
    }

    private static org.apache.rocketmq.common.message.MessageExt readAt(DefaultMQPullConsumer consumer,
                                                                        MessageQueue queue, long offset) throws Exception {
        // 从固定队列读物理位置，只核原消息，不注册订阅或提交位点。
        var pull = consumer.pull(queue, "*", offset, 1, 3000);
        require(pull.getPullStatus() == PullStatus.FOUND && pull.getMsgFoundList().size() == 1
                && pull.getNextBeginOffset() == offset + 1, "未按确切物理位点读回原消息");
        return pull.getMsgFoundList().get(0);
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
