package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import org.springframework.jdbc.core.JdbcTemplate;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.ZipInputStream;

/** 私有过户原件：上传分块、摘要校验、材料版本绑定均在原房源事务锁内执行。 */
public final class ListingTransferAttachments {
    static final int CHUNK=512*1024, MAX=5*1024*1024, FILES=5;
    private static final long STAGE_TTL=24L*60*60*1000;
    private final JdbcTemplate jdbc;
    ListingTransferAttachments(JdbcTemplate jdbc) { this.jdbc=jdbc; }

    public record Upload(UUID attachmentId,String fileName,String contentType,String sha256,Integer totalBytes,
                         Integer chunkIndex,Integer chunkCount,String dataBase64) {}
    public record UploadReceipt(String attachmentId,int receivedChunks,int chunkCount,boolean complete) {}
    public record Metadata(String attachmentId,String fileName,String contentType,int totalBytes,String sha256) {}
    public record Original(Metadata metadata,byte[] content) {}
    private record Stored(Metadata metadata,long listing,String signing,long actor,long broker,int chunks,boolean complete) {}

    UploadReceipt append(long listing,String signing,long actor,long broker,Upload in) {
        if(in==null||in.attachmentId()==null||!validName(in.fileName())||!validType(in.fileName(),in.contentType())
                ||in.sha256()==null||!in.sha256().matches("[a-f0-9]{64}")||in.totalBytes()==null||in.totalBytes()<1||in.totalBytes()>MAX
                ||in.chunkCount()==null||in.chunkCount()!=(in.totalBytes()+CHUNK-1)/CHUNK
                ||in.chunkIndex()==null||in.chunkIndex()<0||in.chunkIndex()>=in.chunkCount()
                ||in.dataBase64()==null||in.dataBase64().length()>((CHUNK+2)/3)*4)throw invalid();
        byte[] content;
        try { content=Base64.getDecoder().decode(in.dataBase64()); }catch(IllegalArgumentException e){throw invalid();}
        if(content.length!=Math.min(CHUNK,in.totalBytes()-in.chunkIndex()*CHUNK))throw invalid();
        String id=in.attachmentId().toString();
        var old=find(id);
        var meta=new Metadata(id,in.fileName(),in.contentType(),in.totalBytes(),in.sha256());
        if(old==null) {
            // 仅回收本经办、同一签约、确切未绑定并超时的临时块；任何既有版本原件不删除。
            var expired=jdbc.queryForList("""
                SELECT a.attachment_id FROM listing_transfer_attachment a
                WHERE a.listing_id=? AND a.signing_id=? AND a.actor_user_id=? AND a.broker_id=? AND a.created_ms<?
                AND NOT EXISTS(SELECT 1 FROM listing_transfer_submission_attachment m WHERE m.attachment_id=a.attachment_id)
                """,String.class,listing,signing,actor,broker,System.currentTimeMillis()-STAGE_TTL);
            for(String key:expired) {
                jdbc.update("DELETE FROM listing_transfer_attachment_chunk WHERE attachment_id=?",key);
                jdbc.update("DELETE FROM listing_transfer_attachment WHERE attachment_id=?",key);
            }
            int pending=jdbc.queryForObject("""
                SELECT COUNT(*) FROM listing_transfer_attachment a WHERE listing_id=? AND signing_id=? AND actor_user_id=? AND broker_id=?
                AND NOT EXISTS(SELECT 1 FROM listing_transfer_submission_attachment m WHERE m.attachment_id=a.attachment_id)
                """,Integer.class,listing,signing,actor,broker);
            if(pending>=FILES)throw conflict();
            jdbc.update("""
                INSERT INTO listing_transfer_attachment(attachment_id,listing_id,signing_id,actor_user_id,broker_id,file_name,
                  content_type,total_bytes,sha256,chunk_count,created_ms,is_complete) VALUES(?,?,?,?,?,?,?,?,?,?,?,FALSE)
                """,id,listing,signing,actor,broker,meta.fileName(),meta.contentType(),meta.totalBytes(),
                HexFormat.of().parseHex(meta.sha256()),in.chunkCount(),System.currentTimeMillis());
        }else{
            requireOwner(old,listing,signing,actor,broker);
            if(!old.metadata().equals(meta)||old.chunks()!=in.chunkCount())throw conflict();
        }
        var existing=jdbc.query("SELECT content FROM listing_transfer_attachment_chunk WHERE attachment_id=? AND chunk_index=?",
                (r,n)->r.getBytes(1),id,in.chunkIndex());
        if(!existing.isEmpty()) {
            if(!MessageDigest.isEqual(existing.get(0),content))throw conflict();
        }else{
            if(old!=null&&old.complete())throw conflict();
            jdbc.update("INSERT INTO listing_transfer_attachment_chunk(attachment_id,chunk_index,content) VALUES(?,?,?)",id,in.chunkIndex(),content);
        }
        int count=jdbc.queryForObject("SELECT COUNT(*) FROM listing_transfer_attachment_chunk WHERE attachment_id=?",Integer.class,id);
        if(count==in.chunkCount()&&(old==null||!old.complete())){
            byte[] all=assemble(meta,in.chunkCount());
            if(!format(meta,all))throw invalid();
            jdbc.update("UPDATE listing_transfer_attachment SET is_complete=TRUE WHERE attachment_id=? AND is_complete=FALSE",id);
        }
        return new UploadReceipt(id,count,in.chunkCount(),count==in.chunkCount());
    }
    void discard(long listing,String signing,long actor,long broker,UUID id) {
        if(id==null)throw invalid();
        var stored=find(id.toString());
        if(stored==null)return;
        requireOwner(stored,listing,signing,actor,broker);
        if(Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM listing_transfer_submission_attachment WHERE attachment_id=?)",Boolean.class,id.toString())))throw conflict();
        jdbc.update("DELETE FROM listing_transfer_attachment_chunk WHERE attachment_id=?",id.toString());
        jdbc.update("DELETE FROM listing_transfer_attachment WHERE attachment_id=?",id.toString());
    }
    List<Metadata> manifest(long listing,String signing,long actor,long broker,List<UUID> ids) {
        if(ids==null||ids.isEmpty())return List.of();
        if(ids.size()>FILES||ids.stream().anyMatch(Objects::isNull)||new HashSet<>(ids).size()!=ids.size())throw invalid();
        return ids.stream().sorted(java.util.Comparator.comparing(UUID::toString)).map(id->{
            Stored s=find(id.toString()); if(s==null)throw denied();
            requireOwner(s,listing,signing,actor,broker);
            if(!s.complete())throw conflict();
            return s.metadata();
        }).toList();
    }
    static String digest(List<Metadata> manifest) {
        // UUID、固定宽度摘要和长度绑定文件元数据；文件名不参与字段边界碰撞。
        StringBuilder data=new StringBuilder("listing-transfer-attachment-manifest:v1");
        for(var m:manifest)data.append('\n').append(m.attachmentId()).append('\n').append(m.sha256()).append('\n')
                .append(m.totalBytes()).append('\n').append(m.contentType()).append('\n')
                .append(AuthzCanonicalHash.bodyHash(m.fileName().getBytes(StandardCharsets.UTF_8)));
        return AuthzCanonicalHash.bodyHash(data.toString().getBytes(StandardCharsets.UTF_8));
    }
    void bind(String submission,List<Metadata> manifest) {
        for(var m:manifest)jdbc.update("INSERT INTO listing_transfer_submission_attachment(submission_id,attachment_id) VALUES(?,?)",submission,m.attachmentId());
    }
    List<Metadata> read(String submission) {
        if(submission==null)return List.of();
        return jdbc.query("""
            SELECT a.attachment_id,a.file_name,a.content_type,a.total_bytes,a.sha256
            FROM listing_transfer_submission_attachment m JOIN listing_transfer_attachment a ON a.attachment_id=m.attachment_id
            JOIN listing_transfer_submission s ON s.submission_id=m.submission_id AND s.listing_id=a.listing_id AND s.signing_id=a.signing_id
                AND s.actor_user_id=a.actor_user_id AND s.broker_id=a.broker_id
            WHERE m.submission_id=? AND a.is_complete=TRUE ORDER BY a.attachment_id
            """,(r,n)->new Metadata(r.getString(1),r.getString(2),r.getString(3),r.getInt(4),HexFormat.of().formatHex(r.getBytes(5))),submission);
    }
    Original original(long listing,String signing,UUID submission,UUID attachment) {
        if(submission==null||attachment==null)throw invalid();
        var saved=find(attachment.toString());
        if(saved==null||saved.listing()!=listing||!saved.signing().equals(signing)||!saved.complete()
                ||!read(submission.toString()).contains(saved.metadata()))throw denied();
        byte[] content=assemble(saved.metadata(),saved.chunks());
        if(!format(saved.metadata(),content))throw conflict();
        return new Original(saved.metadata(),content);
    }
    private Stored find(String id) {
        var rows=jdbc.query("""
            SELECT attachment_id,file_name,content_type,total_bytes,sha256,listing_id,signing_id,actor_user_id,broker_id,chunk_count,is_complete
            FROM listing_transfer_attachment WHERE attachment_id=? FOR UPDATE
            """,(r,n)->new Stored(new Metadata(r.getString(1),r.getString(2),r.getString(3),r.getInt(4),HexFormat.of().formatHex(r.getBytes(5))),
                r.getLong(6),r.getString(7),r.getLong(8),r.getLong(9),r.getInt(10),r.getBoolean(11)),id);
        return rows.isEmpty()?null:rows.get(0);
    }
    private static void requireOwner(Stored s,long listing,String signing,long actor,long broker) {
        if(s.listing()!=listing||!s.signing().equals(signing)||s.actor()!=actor||s.broker()!=broker)throw denied();
    }
    private byte[] assemble(Metadata m,int count) {
        var parts=jdbc.query("SELECT chunk_index,content FROM listing_transfer_attachment_chunk WHERE attachment_id=? ORDER BY chunk_index",
                (r,n)->{ if(r.getInt(1)!=n)throw conflict();return r.getBytes(2); },m.attachmentId());
        if(parts.size()!=count)throw conflict();
        var out=new ByteArrayOutputStream(m.totalBytes());
        for(int i=0;i<parts.size();i++){
            if(parts.get(i).length!=Math.min(CHUNK,m.totalBytes()-i*CHUNK))throw conflict();
            out.writeBytes(parts.get(i));
        }
        byte[] bytes=out.toByteArray();
        if(bytes.length!=m.totalBytes()||!AuthzCanonicalHash.bodyHash(bytes).equals(m.sha256()))throw conflict();
        return bytes;
    }
    private static boolean validName(String name){
        return name!=null&&!name.isBlank()&&name.length()<=180&&!name.contains("/")&&!name.contains("\\")
                &&name.codePoints().noneMatch(c->Character.isISOControl(c)||Character.getType(c)==Character.FORMAT);
    }
    private static boolean validType(String file,String type){
        String n=file.toLowerCase(Locale.ROOT);
        return switch(Objects.toString(type,"")){
            case "application/pdf" -> n.endsWith(".pdf");
            case "application/msword" -> n.endsWith(".doc");
            case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> n.endsWith(".docx");
            case "image/png" -> n.endsWith(".png");
            case "image/jpeg" -> n.endsWith(".jpg")||n.endsWith(".jpeg");
            default -> false;
        };
    }
    private static boolean format(Metadata m,byte[] b){
        return switch(m.contentType()){
            case "application/pdf" -> starts(b,0x25,0x50,0x44,0x46,0x2d)&&new String(b,Math.max(0,b.length-1024),Math.min(1024,b.length),StandardCharsets.ISO_8859_1).contains("%%EOF");
            case "application/msword" -> starts(b,0xd0,0xcf,0x11,0xe0,0xa1,0xb1,0x1a,0xe1);
            case "image/png" -> starts(b,0x89,0x50,0x4e,0x47,0x0d,0x0a,0x1a,0x0a);
            case "image/jpeg" -> starts(b,0xff,0xd8,0xff)&&b.length>=4&&(b[b.length-2]&255)==255&&(b[b.length-1]&255)==217;
            case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> docx(b);
            default -> false;
        };
    }
    private static boolean docx(byte[] b){
        if(!starts(b,0x50,0x4b,0x03,0x04))return false;
        boolean types=false,document=false; long inflated=0; int entries=0;
        // 只校验包结构和有界解压，不解析 XML、不执行宏、不生成服务器预览。
        try(var zip=new ZipInputStream(new ByteArrayInputStream(b))){
            for(var e=zip.getNextEntry();e!=null;e=zip.getNextEntry()){
                if(++entries>1024)return false;
                String name=e.getName();
                if(name.startsWith("/")||name.contains("\\")||Arrays.asList(name.split("/")).contains("..")||name.toLowerCase(Locale.ROOT).contains("vbaproject"))return false;
                types|=name.equals("[Content_Types].xml");document|=name.equals("word/document.xml");
                byte[] buffer=new byte[8192];int n;
                while((n=zip.read(buffer))!=-1)if((inflated+=n)>64L*1024*1024)return false;
            }
            return types&&document;
        }catch(java.io.IOException e){return false;}
    }
    private static boolean starts(byte[] b,int... magic){if(b.length<magic.length)return false;for(int i=0;i<magic.length;i++)if((b[i]&255)!=magic[i])return false;return true;}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
