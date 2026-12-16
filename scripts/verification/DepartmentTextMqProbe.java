import com.alibaba.fastjson2.JSON;
import org.apache.rocketmq.common.message.MessageConst;
import org.apache.rocketmq.tools.admin.DefaultMQAdminExt;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;

/** 管理员只读对账，不注册消费者、不订阅主题或写入消费进度。 */
class DepartmentTextMqProbe {
    public static void main(String[] args) throws Exception {
        if ((args.length!=2 && args.length!=3) || !args[0].matches("127[.]0[.]0[.]1:[0-9]{4,5}")
                || !args[1].matches("bk-internal-text-[a-zA-Z0-9_-]{1,76}"))
            throw new IllegalArgumentException("仅允许隔离回环专用主题");
        var admin=new DefaultMQAdminExt(3000);
        admin.setNamesrvAddr(args[0]);
        admin.setAdminExtGroup("internal-text-audit-"+UUID.randomUUID());
        admin.setVipChannelEnabled(false);
        admin.start();
        try {
            var offsets=admin.examineTopicStats(args[1]).getOffsetTable();
            require(offsets.size()==1,"隔离主题必须只有一个队列");
            var entry=offsets.entrySet().iterator().next();
            require(entry.getKey().getTopic().equals(args[1]) && entry.getValue().getMinOffset()==0,"不是确切主题原位点");
            if (args.length==2) {
                require(entry.getValue().getMaxOffset()==0,"独占主题初始不是空");
                System.out.println("INTERNAL_TEXT_BROKER_EXCLUSIVE_EMPTY_OK");
                return;
            }
            if ("--observe-offset".equals(args[2])) {
                System.out.println("INTERNAL_TEXT_BROKER_DIAGNOSTIC_MAX_OFFSET="+entry.getValue().getMaxOffset());
                return;
            }
            require(entry.getValue().getMaxOffset()==1,"隔离主题不是唯一原消息");
            var record=JSON.parseObject(Files.readString(Path.of(args[2])));
            var receipt=record.getJSONObject("queue");
            var ack=receipt.getJSONObject("ack");
            var accepted=record.getJSONObject("receipt");
            String key=receipt.getString("attemptId");
            require(key.matches("[0-9a-f-]{36}") && receipt.getString("outcome").equals("ENQUEUED"),"未收到已入队原回执");
            long start=System.currentTimeMillis()-600_000L;
            var matches=admin.queryMessage(args[1],key,2,start,System.currentTimeMillis()+60_000L).getMessageList();
            require(matches.size()==1,"确切消息键不是唯一");
            var item=matches.get(0);
            require(args[1].equals(item.getTopic()) && key.equals(item.getKeys()) && "INTERNAL_DEPARTMENT_TEXT_REQUESTED".equals(item.getTags())
                    && args[1].equals(ack.getString("topic")) && ack.getString("broker").equals(entry.getKey().getBrokerName())
                    && item.getQueueId()==ack.getIntValue("queue") && item.getQueueId()==entry.getKey().getQueueId()
                    && item.getQueueOffset()==ack.getLongValue("offset") && item.getQueueOffset()==0,"原 ACK 队列位点不一致");
            String brokerMessageId=item.getProperty(MessageConst.PROPERTY_UNIQ_CLIENT_MESSAGE_ID_KEYIDX);
            require(ack.getString("messageId").equals(brokerMessageId),"原 Broker 消息 ID 不一致");
            var json=JSON.parseObject(new String(item.getBody(),StandardCharsets.UTF_8));
            require(json.keySet().equals(Set.of("applicationId","workId","revision","contentSha256","companyId","departmentId","targetId","targetVersion")),
                    "内部消息携带了多余数据");
            require(json.getString("applicationId").equals(accepted.getString("applicationId"))
                    && json.getString("workId").equals(accepted.getString("workId"))
                    && json.getLongValue("revision")==accepted.getLongValue("revision")
                    && json.getString("contentSha256").equals(accepted.getString("contentSha256"))
                    && json.getLongValue("companyId")==50L && json.getLongValue("departmentId")==81L
                    && json.getString("targetId").equals("00000000-0000-4000-8000-000000000270")
                    && json.getLongValue("targetVersion")==1L,"冻结申请或目标不匹配");
            System.out.println("INTERNAL_TEXT_BROKER_ONE_EXACT_PHYSICAL_MESSAGE_OK");
        } finally { admin.shutdown(); }
    }

    private static void require(boolean passed,String message) {
        if (!passed) throw new AssertionError(message);
    }
}
