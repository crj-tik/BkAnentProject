"""从同一次已通过的候选 reactor 复制已有产物，不合入不同工作树、容器或任意历史报告。"""
import hashlib,json,os,shutil,subprocess,sys
from pathlib import Path
from xml.etree import ElementTree as ET
root=Path(sys.argv[1]).resolve();dst=Path(sys.argv[2]).resolve()
if not dst.is_dir() or any(dst.iterdir()) or dst.stat().st_mode&0o077:raise SystemExit('冻结目录必须是空的私有目录')
reports={
 'agent-service':('com.bkanent.agent.studio.StudioCustomerConversationTest','com/bkanent/agent/studio/StudioCustomerReferenceAdapter.class','com/bkanent/agent/studio/StudioV3IngressFixture.class'),
 'customer-service':('com.bkanent.customer.service.impl.StudioCustomerReferenceRpcTest','com/bkanent/customer/rpc/CustomerStudioReferenceRpcServiceImpl.class','com/bkanent/customer/service/impl/StudioCustomerReferenceRehearsal.class')}
checks=list(reports.items())
if "--match" in sys.argv:
 checks.append(("customer-service",("com.bkanent.customer.service.impl.CustomerMatchingA2aTest",
      "com/bkanent/customer/a2a/CustomerMatchingWorkflowHandler.class","com/bkanent/customer/service/impl/CustomerMatchingA2aTest.class")))
dirs={};jars={};facts={};hashfile=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
for module,(name,prod,test) in checks:
 target=root/module/'target';report=target/'surefire-reports'/('TEST-'+name+'.xml')
 if not report.is_file():raise SystemExit('缺少指定候选报告：'+str(report))
 for p in [target/'classes'/prod,target/'test-classes'/test]:
  if not p.is_file():raise SystemExit('缺少候选类：'+str(p))
 suite=ET.parse(report).getroot()
 if suite.get('name')!=name or int(suite.get('tests','0'))<=int(suite.get('skipped','0')) or int(suite.get('failures','1'))!=0 or int(suite.get('errors','1'))!=0:raise SystemExit('指定测试未通过：'+name)
 paths=suite.find('.//property[@name="java.class.path"]')
 if paths is None:raise SystemExit('报告缺少当前 Maven/Java classpath：'+name)
 found=set()
 for item in paths.get('value').split(os.pathsep):
  if not item:continue  # Surefire 可能留空尾段；绝不因此把当前目录装入测试运行。
  p=Path(item).resolve()
  if p.is_dir():
   if not p.is_relative_to(root) or p.name not in {'classes','test-classes'} or p.parent.name!='target':raise SystemExit('报告包含其他工作树或非标准目录：'+str(p))
   rel=p.relative_to(root);found.add(rel)
   if rel not in dirs:
    dest=dst/'freeze'/rel;shutil.copytree(p,dest);dirs[rel]=dest
  elif p.is_file() and p.suffix=='.jar':
   if '/com/bkanent/' in p.as_posix():raise SystemExit('只允许同树 reactor 的产品类，拒绝本地历史产品 jar：'+str(p))
   # 同名依赖若不是同一个文件须证实 byte-identical，不静默引入不同版本。
   prev=jars.setdefault(p.name,p)
   if prev!=p and hashfile(prev)!=hashfile(p):raise SystemExit('依赖重名且内容不一致：'+p.name)
  else:raise SystemExit('报告 classpath 无法复现：'+str(p))
 if not {Path(module)/'target'/v for v in ('classes','test-classes')}<=found:raise SystemExit('报告并非该工作树构建：'+name)
 facts[name]={'module':module,'test':name,'reportDigest':hashfile(report),'ran':int(suite.get('tests')),'compiledClassDigest':hashfile(target/'classes'/prod),'fixtureDigest':hashfile(target/'test-classes'/test)}
worktree=dst/'worktree';shutil.copytree(root/'sql',worktree/'sql');(worktree/'agent-service').mkdir()
if "--match" in sys.argv:
 (worktree/'customer-service').mkdir()
 target=worktree/'scripts/verification/fixtures';target.mkdir(parents=True)
 shutil.copy2(root/'scripts/verification/fixtures/customer-hr-case-effective-cas.sql',target)
 engine=next(p for p in jars.values() if p.name.startswith('junit-platform-engine-'))
 version=engine.parent.name
 launcher=engine.parent.parent.parent/'junit-platform-launcher'/version/('junit-platform-launcher-'+version+'.jar')
 if not launcher.is_file():raise SystemExit('匹配回环缺同版 JUnit launcher')
 jars[launcher.name]=launcher
(dst/'classpath').write_text(os.pathsep.join(map(str,[*dirs.values(),*jars.values()])))
(dst/'source.json').write_text(json.dumps({'revision':subprocess.check_output(['git','-C',str(root),'rev-parse','HEAD'],text=True).strip(),'reports':facts},indent=2,ensure_ascii=False))
