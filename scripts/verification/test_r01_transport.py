"""回放离线最小事件，验证连接归属、并发串题和故障退出边界。"""
from dataclasses import replace
from pathlib import Path
import runpy
import unittest
import uuid

B = runpy.run_path(str(Path(__file__).with_name("r01_transport_audit.py")))
A = B["A"]
RAG = "rag-service"


def span(op, at, ns=0, thread=1, value=0, key=0, flag=0):
    return A["Event"](RAG,op,thread,at,ns,value,key,flag)


def window(code):
    ident = uuid.UUID("ffffffff-ffff-4fff-8fff-ffffffffffff")
    signed = lambda n: (n + 2**63) % 2**64 - 2**63
    mark = span("RAG_ID",1,value=signed(ident.int>>64),key=signed(ident.int))
    data = [mark,span("RAG_RPC",2,90,flag=int(code!="FIRST")),span("QUEUED_KEYWORD",5,3,value=70),
            span("WORK_KEYWORD",7,64,2,70),span("APP_ATTEMPT",8,thread=2),span("ES_SEARCH",9,10,2,flag=1),
            span("FAULT_"+code,17,thread=2)]
    if code == "TIMEOUT":
        data.append(span("CANCELLED",70,thread=2))
        answer = "FAIL RagException TIMEOUT"
    else:
        data += [span("APP_ATTEMPT",28,thread=2),span("ES_SEARCH",30,8,2,flag=int(code=="ALWAYS"))]
        if code=="ALWAYS":
            data.append(span("FAULT_ALWAYS",36,thread=2))
            answer = "FAIL RagException DEPENDENCY_UNAVAILABLE"
        else:
            answer = "OK "+str(ident)+" 80 80"
    return {"id":str(ident)},data,answer


class TransportTest(unittest.TestCase):
    def test_same_port_different_connections(self):
        old = B["tcp_sample"](["19 48100 443 22 44 0 0 2 1","20 48102 443 15 19 0 0 1 1"], RAG)
        new = B["tcp_sample"](["19 48100 443 37 55 5 1 4 2","20 48102 443 22 49 0 0 2 2"], RAG)
        rows,closed = B["diff"](old,new)
        self.assertEqual(0,closed)
        self.assertEqual([(15,11,5,1),(7,30,0,0)],[(r["tx"],r["rx"],r["retrans"],r["retransSegments"]) for r in rows])

    def test_port_reuse_reports_close_and_open(self):
        old = B["tcp_sample"](["19 48100 443 22 44 0 0 2 1"],RAG)
        new = B["tcp_sample"](["20 48100 443 17 11 0 0 1 1"],RAG)
        rows,closed = B["diff"](old,new)
        self.assertEqual((1,True,17),(closed,rows[0]["created"],rows[0]["tx"]))

    def test_invalid_or_conflicting_sockets(self):
        row = "19 48000 19530 22 44 0 0 2 1"
        for lines in ([row,row],[row.replace("19530","8848")],[row.replace("22","-1")],[row+" 0"]):
            with self.assertRaises(ValueError):
                B["tcp_sample"](lines,RAG)
        for line in (row.replace("48000","48001"),row.replace("44","43")):
            with self.assertRaises(ValueError):
                B["diff"](B["tcp_sample"]([row],RAG),B["tcp_sample"]([line],RAG))

    def test_database_requires_unique_bidirectional_match(self):
        rows = [dict(tx=3,rx=7),dict(tx=9,rx=10),dict(tx=1,rx=2)]
        self.assertEqual(rows[:2],B["db_match"](rows,12,17))
        self.assertEqual([],B["db_match"](rows,0,0))
        self.assertIsNone(B["db_match"](rows,12,10))
        self.assertIsNone(B["db_match"](rows+[dict(tx=12,rx=17)],12,17))

    def test_concurrent_ownership_not_completion_order(self):
        stamp,events,_ = window("FIRST")
        extra = [span("RAG_RPC",3,30,3),span("QUEUED_KEYWORD",4,3,3,71),span("WORK_KEYWORD",6,11,4,71)]
        parent,work = B["owner"](extra+events,stamp["id"])
        self.assertEqual(1,parent.thread)
        self.assertEqual([2],[w.thread for w in work])
        self.assertEqual(30,B["overlap"](extra+events,"RAG_RPC"))

    def test_distinct_thread_is_not_enough_for_overlap(self):
        self.assertEqual(0,B["overlap"]([span("RAG_RPC",1,9),span("RAG_RPC",10,14,3)],"RAG_RPC"))

    def test_missing_reused_or_orphaned_signals_are_rejected(self):
        stamp,events,_ = window("ALWAYS")
        for broken in (events[1:],events+[events[0]],events+[events[3]],events[:2]+events[3:]):
            with self.assertRaises(ValueError):
                B["owner"](broken,stamp["id"])

    def test_retries_and_timeout_exits(self):
        for code,attempts in (("FIRST",2),("ALWAYS",2),("TIMEOUT",1)):
            stamp,events,answer = window(code)
            self.assertEqual(attempts,B["fault_check"](code,stamp,events,answer)["attempts"])
            with self.assertRaises(ValueError):
                B["fault_check"](code,stamp,events,answer+" wrong")
            with self.assertRaises(ValueError):
                B["fault_check"](code,stamp,events[:-1] if code!="FIRST" else events[:-2],answer)

    def test_failure_cannot_continue_to_domain_or_model(self):
        stamp,events,answer = window("ALWAYS")
        for op in ("DOMAIN","LEDGER","GUARDED_HTTP"):
            with self.assertRaisesRegex(ValueError,"EXIT"):
                B["fault_check"]("ALWAYS",stamp,events+[span(op,80)],answer)

    def test_retry_outside_stage_is_not_counted(self):
        stamp,events,answer = window("FIRST")
        events[-2] = replace(events[-2],thread=5)
        with self.assertRaisesRegex(ValueError,"FAULT"):
            B["fault_check"]("FIRST",stamp,events,answer)

    def test_shared_window_values_are_never_split_by_two(self):
        rows = [dict(label="pair",queries=[dict(devIndex=1),dict(devIndex=2)])]
        output = B["table"]({"rows":rows}).splitlines()
        self.assertTrue(output[1].startswith("pair,1,"))
        self.assertEqual("pair,2",output[2].rstrip(","))

    def test_tls_uses_guarded_order_even_when_worker_changes(self):
        calls = [span("GUARDED_HTTP",1,thread=3),span("GUARDED_HTTP",3,thread=2)]
        data = [span(op,at,thread=thread,value=size,key=443) for at,(op,thread,size) in enumerate(
                [("TX",3,100),("RX",3,12),("RX",3,3),("TX",2,20),("TX",2,12),("RX",2,8)])]
        self.assertEqual([(100,15),(32,8)],list(B["model_stream"](data[::-1],calls).values()))
        for broken in (data[:-1],data+[span("TX",12,thread=3,value=8,key=443)]):
            with self.assertRaisesRegex(ValueError,"TLS_SEQUENCE"):
                B["model_stream"](broken,calls)
        with self.assertRaisesRegex(ValueError,"TLS_THREAD"):
            B["model_stream"](data,calls[::-1])


if __name__ == "__main__":
    unittest.main()
