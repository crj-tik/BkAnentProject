import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.apache.rocketmq.client.consumer.DefaultMQPullConsumer;
import org.apache.rocketmq.client.consumer.PullStatus;

/** 只读本轮本机测试主题；不消费落点、不签发回执、不补投。 */
class PackagedHrInternalCaseMqBrokerRead {
    public static void main(String[] args) throws Exception {
        boolean voidCheck=args.length==4&&"completed-trade-void".equals(args[3]);
        final int originalCount=voidCheck?1:2;
        require((args.length==3||voidCheck)&&NetworkInterface.networkInterfaces().allMatch(n->"lo".equals(n.getName()))
                &&args[0].matches("127[.]0[.]0[.]1:[0-9]{4,5}")
                &&args[1].matches("bk-marketing-publication-it-case-[A-Za-z0-9_-]{1,65}"));
        var proof=JSON.parseArray(Files.readString(Path.of(args[2])));
        require(proof.size()==originalCount);
        Map<String,JSONObject> expected=new HashMap<>();
        for(int i=0;i<proof.size();i++){
            var item=proof.getJSONObject(i);
            require(item.getString("messageKey").equals(UUID.fromString(item.getString("messageKey")).toString()));
            require(expected.put(item.getString("messageKey"),item)==null);
        }
        var consumer=new DefaultMQPullConsumer("local-hr-mq-read-"+UUID.randomUUID());
        consumer.setNamesrvAddr(args[0]);consumer.setVipChannelEnabled(false);
        consumer.setBrokerSuspendMaxTimeMillis(1000);consumer.setConsumerTimeoutMillisWhenSuspend(3000);
        consumer.start();
        try{
            var queues=consumer.fetchSubscribeMessageQueues(args[1]);require(queues.size()==1);
            var queue=queues.iterator().next();
            require(consumer.minOffset(queue)==0&&consumer.maxOffset(queue)==originalCount);
            for(int offset=0;offset<originalCount;offset++){
                var parsed=consumer.pull(queue,"*",offset,1,3000);
                require(parsed.getPullStatus()==PullStatus.FOUND&&parsed.getMsgFoundList().size()==1&&parsed.getNextBeginOffset()==offset+1);
                var msg=parsed.getMsgFoundList().get(0);var body=JSON.parseObject(new String(msg.getBody(),StandardCharsets.UTF_8));
                var bound=expected.remove(msg.getKeys());
                require(bound!=null&&args[1].equals(msg.getTopic())&&msg.getQueueOffset()==offset&&queue.getQueueId()==msg.getQueueId());
                boolean group=bound.containsKey("groupRef");
                String type=group?"INTERNAL_CASE_GROUP_MQ_REQUESTED":"INTERNAL_CASE_MQ_REQUESTED";
                require(type.equals(msg.getTags())&&body.keySet().equals(Set.of("schemaVersion","type","companyId","departmentId","messageKey","receiptId",
                                  "approvalId","snapshotHash",group?"groupRef":"caseRef",group?"images":"image")));
                require(body.getIntValue("schemaVersion")==1&&type.equals(body.getString("type"))
                      &&"50".equals(body.getString("companyId"))&&bound.getString("department").equals(body.getString("departmentId"))
                      &&bound.getString("messageKey").equals(body.getString("messageKey"))&&bound.getString("receiptId").equals(body.getString("receiptId"))
                      &&bound.getString("decision").equals(body.getString("approvalId"))&&body.getString("snapshotHash").matches("[a-f0-9]{64}"));
                if(group){
                    require(bound.getJSONObject("groupRef").equals(body.getJSONObject("groupRef"))
                            &&bound.getJSONArray("orderedImages").equals(body.getJSONArray("images"))
                            &&body.getJSONArray("images").size()==2);
                    continue;
                }
                var ref=body.getJSONObject("caseRef"); var image=body.getJSONObject("image");
                require(ref.keySet().equals(Set.of("draftId","revision","frozenHash","packetId","previewSha256"))
                      &&bound.getString("draftId").equals(ref.getString("draftId"))&&ref.getIntValue("revision")==1
                      &&bound.getString("preview").equals(ref.getString("previewSha256"))
                      &&image.keySet().equals(Set.of("assetId","version","contentHash"))&&image.getIntValue("version")==1
                      &&bound.getString("imageId").equals(image.getString("assetId"))&&bound.getString("imageHash").equals(image.getString("contentHash")));
            }
            require(expected.isEmpty());
            System.out.println(voidCheck?"TRADE_VOID_NATIVE_EXACT_ONE_ORIGINAL_BROKER_ACK_NO_RESEND_OK":
                    "HR_STATION_LOOPBACK_BROKER_EXACT_TWO_ORIGINAL_KEYS_IMAGE_AND_NO_REQUEUE_OK");
        }finally{consumer.shutdown();}
    }
    private static void require(boolean ok){if(!ok)throw new IllegalStateException("本轮隔离 MQ 物理消息与原回执不符");}
}
