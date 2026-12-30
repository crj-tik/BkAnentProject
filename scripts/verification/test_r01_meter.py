"""离线构造计量边界，不启动容器、不发送模型请求。"""
from dataclasses import replace
from pathlib import Path
import runpy
import unittest

A = runpy.run_path(str(Path(__file__).with_name("r01_meter_audit.py")))
Event = A["Event"]
RAG = "rag-service"
AUTH = "auth-service"


def span(op, start, ns=0, thread=1, value=0, service=RAG):
    return Event(service, op, thread, start, ns, value, 0, 0)


def frames():
    return [
        Event(RAG, "REQUEST", 1, 10, 0, 7090, 17, 0),
        Event(AUTH, "REQUEST_IN", 2, 15, 0, 7090, 17, 300),
        Event(RAG, "RESPONSE_IN", 3, 18, 0, 7090, 17, 55)
    ]


class MeterTest(unittest.TestCase):
    def test_frame_key_uses_both_ports_and_id(self):
        data = frames()
        pairs = A["pair_rpc"](data + [replace(e, value=7001) for e in data])
        self.assertEqual(2, len({v["id"] for v in pairs}))
        self.assertEqual((300, 55, 8), tuple(pairs[0][k] for k in ("sent","received","elapsedNs")))

    def test_missing_duplicate_wrong_return_or_reversed_frames(self):
        a,b,c = frames()
        for items in ([a,c], [a,b,c,c], [a,b,replace(c,service=AUTH)], [a,replace(b,flag=15),c],
                      [a,b,replace(c,at=13)], [a,b,replace(c,key=33)]):
            with self.subTest(items=items), self.assertRaises(ValueError):
                A["pair_rpc"](items)

    def test_busy_and_waiting_half_open_intervals(self):
        self.assertEqual(2, A["peak"]([(10,20),(12,13),(13,18),(12,12)]))
        self.assertEqual(0, A["peak"]([]))

    def test_dispatch_is_not_worker_duration(self):
        items = [span("QUEUED_VECTOR",10,7,value=80), span("QUEUED_KEYWORD",11,3,value=80),
                 span("WORK_VECTOR",16,12,2,80), span("WORK_KEYWORD",18,12,3,80),
                 span("APP_ATTEMPT",17,thread=2), span("APP_ATTEMPT",19,thread=3),
                 span("APP_ATTEMPT",23,thread=2)]
        result = A["stages"](items)
        self.assertEqual((2,2), (result["activePeak"],result["queuedPeak"]))
        self.assertEqual([6,7], [w["queueNs"] for w in result["stages"]])
        self.assertEqual([1,0], [w["retries"] for w in result["stages"]])
        self.assertEqual([52,50], [w["remainingNs"] for w in result["stages"]])
        for broken in (items[:-2]+items[-1:],items[1:],items+[items[0]],items+[span("APP_ATTEMPT",32)]):
            with self.assertRaises(ValueError):
                A["stages"](broken)

    def test_sql_uses_process_thread_and_full_span(self):
        data = [span("RPC_PROVIDER",3,50),span("DOMAIN",8,20),span("DB_LEASE",8,3),
                span("SQL",12,12),span("SQL",13,4,2),span("SQL",50,6),span("SQL",14,2,service=AUTH),
                span("MYSQL_CMD",12,5),span("WORK_LEDGER",64,10,3),span("SQL",68,1,3)]
        result = A["sql"](data)
        self.assertEqual((2,2,13,1,1), tuple(result[RAG][k] for k in ("sql","otherSql","elapsedNs","leases","mysqlCommands")))
        self.assertEqual(0, result[AUTH]["sql"])
        self.assertEqual(1, result[AUTH]["otherSql"])

    def test_retries_are_grouped_within_each_logical_call(self):
        for k,parent,child in (("milvus","MV_LOGICAL","MV_ATTEMPT"),("http","HTTP_CALL","HTTP_ATTEMPT"),
                               ("dubbo","RPC_LOGICAL","RPC_ATTEMPT"),("spring","SPRING_RETRY","SPRING_ATTEMPT")):
            data = [span(parent,5,20),span(parent,26,10),span(child,7),span(child,12),
                    span(child,29),span(child,8,thread=2)]
            with self.subTest(k=k):
                self.assertEqual(dict(logical=2,attempts=4,retries=1,outside=1), A["retries"](data)[k])

    def test_duplicate_logical_ownership_fails(self):
        data = [span("HTTP_CALL",5,20),span("HTTP_CALL",6,10),span("HTTP_ATTEMPT",7)]
        with self.assertRaisesRegex(ValueError,"NESTING"):
            A["retries"](data)

    def test_grpc_prior_attempt_and_es_nested_dispatch_are_distinct(self):
        result = A["retries"]([span("GRPC_CALL",1),span("GRPC_STREAM",2),span("GRPC_STREAM",3,value=1),
                               span("ES_CLIENT",1,10),span("ES_CLIENT",2,4)])
        self.assertEqual(1, result["grpc"]["retriesWithPriorAttempts"])
        self.assertEqual(dict(methodEntries=2,outer=1,nested=1), result["es"])

    def test_counter_missing_or_reset(self):
        for pair in ((None,1),(10,None),(None,None)):
            self.assertIsNone(A["delta"](*pair))
        self.assertEqual(0,A["delta"](5,5))
        with self.assertRaisesRegex(ValueError,"RESET"):
            A["delta"](5,4)

    def test_network_excludes_control_ports(self):
        data = [replace(span(op,3,value=size),key=port)
                for op,size,port in (("RX",39,443),("TX",66,443),("RX",59,8848),("TX",20,3306))]
        result = A["network"](data)
        self.assertEqual({"RX":39,"TX":66}, result["model"])
        self.assertEqual(20, result["mysql"]["TX"])
        self.assertEqual(125, sum(sum(v.values()) for v in result.values()))

    def test_nearest_rank_with_small_samples(self):
        self.assertEqual({"50":11,"95":21,"99":22,"100":22}, A["stats"](list(range(22,0,-1))))
        for bad in ([],[-1,1]):
            with self.assertRaises(ValueError):
                A["stats"](bad)

    def test_scope_cannot_escape(self):
        for name in ("../run06","run001","run06/a","run06.txt","run06\n"):
            with self.assertRaises(ValueError):
                A["F"]["scope"](name)


if __name__ == "__main__":
    unittest.main()
