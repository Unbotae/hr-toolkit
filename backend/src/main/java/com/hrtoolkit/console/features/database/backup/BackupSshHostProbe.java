package com.hrtoolkit.console.features.database.backup;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.HostKeyRepository;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.UserInfo;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/** Reads the signed server host key, then rejects the handshake before client authentication. */
public final class BackupSshHostProbe {
    private BackupSshHostProbe() {}

    public static Map<String,String> probe(ToolkitConfig node, String host, int port, String requestedType) throws IOException {
        checkTarget(node,host,port);
        ToolkitConfig.DatabaseBackup previous = node.getDatabaseBackup();
        String keyType = requestedType;
        if (sameTarget(previous,host,port) && previous.getSshHostKeyType()!=null) keyType=previous.getSshHostKeyType();
        String algorithms=algorithms(keyType);
        Capture capture=new Capture();
        JSch ssh=new JSch();
        ssh.setHostKeyRepository(capture);
        try {
            Session session=ssh.getSession("host-key-inspection",host,port);
            session.setConfig("StrictHostKeyChecking","yes");
            session.setConfig("PreferredAuthentications","none");
            if (algorithms!=null) session.setConfig("server_host_key",algorithms);
            session.setTimeout(5000);
            try { session.connect(5000); }
            finally { session.disconnect(); }
        } catch (JSchException rejected) {
            if (capture.key==null) throw new IOException("未能获取数据库 SSH 主机公钥，请核对地址、端口和密钥类型",rejected);
        }
        if (capture.key==null) throw new IOException("数据库 SSH 服务器未提供主机公钥");
        try {
            String fingerprint="SHA256:"+Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(capture.key));
            checkPin(previous,host,port,fingerprint);
            String type=new HostKey(host,capture.key).getType();
            Map<String,String> result=new LinkedHashMap<>();
            result.put("sshHostFingerprint",fingerprint);
            if (type.startsWith("ecdsa-")) result.put("sshHostKeyType","ECDSA");
            else if ("ssh-ed25519".equals(type)) result.put("sshHostKeyType","ED25519");
            else if ("ssh-rsa".equals(type)) result.put("sshHostKeyType","RSA");
            else throw new IOException("不支持的 SSH 主机公钥类型");
            return result;
        } catch (java.security.NoSuchAlgorithmException|JSchException invalid) {
            throw new IOException("无法识别服务器公钥",invalid);
        }
    }

    static String algorithms(String type) {
        switch (type==null?"":type) {
            case "": return null;
            case "ED25519": return "ssh-ed25519";
            case "ECDSA": return "ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521";
            case "RSA": return "rsa-sha2-512,rsa-sha2-256";
            default: throw new IllegalArgumentException("SSH 主机公钥类型无效");
        }
    }

    public static void checkTarget(ToolkitConfig node,String host,int port) {
        if (!node.getInitialization().isDatabaseVerified() || host==null || host.isEmpty() || port<1 || port>65535
                || !(host.equalsIgnoreCase(node.getInitialization().getDatabase().getHost()) || sameTarget(node.getDatabaseBackup(),host,port)))
            throw new IllegalArgumentException("请使用当前已验证数据库绑定或已登记备份 SSH 目标");
    }
    private static boolean sameTarget(ToolkitConfig.DatabaseBackup saved,String host,int port) {
        return saved.getHost()!=null && saved.getHost().equalsIgnoreCase(host) && saved.getSshPort()==port;
    }
    public static void checkPin(ToolkitConfig.DatabaseBackup saved,String host,int port,String observed) {
        if (sameTarget(saved,host,port) && saved.getSshHostFingerprint()!=null && !saved.getSshHostFingerprint().equals(observed))
            throw new IllegalArgumentException("数据库 SSH 主机指纹已变化，已拒绝连接");
    }

    private static final class Capture implements HostKeyRepository {
        byte[] key;
        @Override public int check(String host,byte[] serverKey) { key=serverKey.clone(); return NOT_INCLUDED; }
        @Override public void add(HostKey key,UserInfo user) {}
        @Override public void remove(String host,String type) {}
        @Override public void remove(String host,String type,byte[] key) {}
        @Override public String getKnownHostsRepositoryID() { return "backup-host-key-inspection"; }
        @Override public HostKey[] getHostKey() { return new HostKey[0]; }
        @Override public HostKey[] getHostKey(String host,String type) { return new HostKey[0]; }
    }
}
