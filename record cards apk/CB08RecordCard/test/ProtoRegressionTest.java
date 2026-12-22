import java.util.List;
import java.util.Arrays;

public class ProtoRegressionTest {
    static int pass=0, fail=0;
    static void check(String name, boolean ok, String detail){
        if(ok){ pass++; System.out.println("PASS  " + name); }
        else { fail++; System.out.println("FAIL  " + name + "  -> " + detail); }
    }
    static String hex(byte[] b){ return com.cb08.recordcard.Protocol.hex(b); }
    static byte[] unhex(String s){
        String[] t = s.trim().split("\\s+");
        byte[] o = new byte[t.length];
        for(int i=0;i<t.length;i++) o[i]=(byte)Integer.parseInt(t[i],16);
        return o;
    }

    public static void main(String[] a) throws Exception {
        // 1. CRC-16/XMODEM 标准检验向量
        int crc = com.cb08.recordcard.Protocol.crc16("123456789".getBytes("US-ASCII"));
        check("CRC-16/XMODEM(\"123456789\")==0x31C3", crc==0x31C3, String.format("got 0x%04X",crc));

        // 2. 真机成功帧复现（协议 7.3 节）
        String want = "5a 03 9e 20 1e 00 02 02 00 00 00 00 6e 6f 74 65 32 30 32 36 30 37 31 30 2d 31 36 32 39 33 38 2e 77 61 76 00";
        byte[] fn = new byte[24];
        byte[] nb = "note20260710-162938.wav".getBytes("US-ASCII");
        System.arraycopy(nb,0,fn,0,nb.length);
        byte[] params = new byte[28];
        System.arraycopy(fn,0,params,4,24);
        byte[] got = com.cb08.recordcard.Protocol.buildCmd(3, 2, 2, params);
        check("2-2 请求帧与真机一致（36B）", hex(got).equalsIgnoreCase(want.replaceAll("\\s+"," ").trim()), "\n  got  "+hex(got)+"\n  want "+want);
        check("2-2 帧长度 == 36", got.length==36, "len="+got.length);

        // 3. 端序：LEN 小端、offset 小端、列表字段大端
        check("LEN 小端 (字节4,5)", (got[4]&0xFF)==30 && (got[5]&0xFF)==0, "len bytes="+(got[4]&0xFF)+","+(got[5]&0xFF));

        // 4. FrameParser 跨分片重组
        final byte[][] out = new byte[1][];
        final int[] n = {0};
        com.cb08.recordcard.FrameParser fp = new com.cb08.recordcard.FrameParser();
        com.cb08.recordcard.FrameParser.Sink sink = new com.cb08.recordcard.FrameParser.Sink(){
            public void onFrame(byte[] p){ out[0]=p; n[0]++; }
            public void onBadFrame(byte[] r,int g,int c){ System.out.println("  bad frame "+hex(r)); }
        };
        fp.feed(Arrays.copyOfRange(got,0,7), sink);
        check("半帧不触发回调", n[0]==0, "n="+n[0]);
        fp.feed(Arrays.copyOfRange(got,7,got.length), sink);
        check("跨 2 片重组成功", n[0]==1 && out[0].length==30, "n="+n[0]+" len="+(out[0]==null?0:out[0].length));
        check("重组后 TYPE=2 CMD=2", (out[0][0]&0xFF)==2 && (out[0][1]&0xFF)==2, hex(out[0]));

        // 5. 一个通知含多帧 + 前导噪声
        fp.reset();
        n[0]=0;
        byte[] noise = new byte[]{0x11,0x22};
        byte[] two = new byte[noise.length + got.length*2];
        System.arraycopy(noise,0,two,0,noise.length);
        System.arraycopy(got,0,two,noise.length,got.length);
        System.arraycopy(got,0,two,noise.length+got.length,got.length);
        fp.feed(two, sink);
        check("含噪声的多帧通知解析出 2 帧", n[0]==2, "n="+n[0]);

        // 6. 损坏帧丢弃后仍能继续同步
        fp.reset(); n[0]=0;
        byte[] bad = got.clone(); bad[10] ^= 0xFF;
        byte[] mix = new byte[bad.length+got.length];
        System.arraycopy(bad,0,mix,0,bad.length);
        System.arraycopy(got,0,mix,bad.length,got.length);
        fp.feed(mix, sink);
        check("CRC 错误帧被丢弃、后续帧仍解析", n[0]==1 && fp.getBadCount()==1, "n="+n[0]+" bad="+fp.getBadCount());

        // 7. 文件列表条目解析（28B：time 4B BE + size 4B BE + name 20B）
        byte[] listPayload = new byte[4 + 28];
        com.cb08.recordcard.Protocol.writeBE32(listPayload,0,1);
        com.cb08.recordcard.Protocol.writeBE32(listPayload,4,75);        // time=75s
        com.cb08.recordcard.Protocol.writeBE32(listPayload,8,2400);      // size=2400B
        byte[] name = "note20260710-162938.".getBytes("US-ASCII");
        System.arraycopy(name,0,listPayload,12,name.length);
        check("列表 count 大端解析", com.cb08.recordcard.Protocol.readBE32(listPayload,0)==1, "");
        com.cb08.recordcard.FileEntry e = com.cb08.recordcard.FileEntry.parse(listPayload,4);
        check("条目 time==75", e.time==75, "time="+e.time);
        check("条目 size==2400", e.size==2400, "size="+e.size);
        check("条目 rawName 保留原样", e.rawName.equals("note20260710-162938."), "raw='"+e.rawName+"'");
        check("base 去掉尾部点号", e.base.equals("note20260710-162938"), "base='"+e.base+"'");
        List<String> c = e.candidates();
        check("候选名首选 base.wav", c.get(0).equals("note20260710-162938.wav"), c.toString());
        check("候选名次选 base.opus", c.get(1).equals("note20260710-162938.opus"), c.toString());
        check("候选名兜底为列表原名", c.get(2).equals("note20260710-162938."), c.toString());
        check("条目保留 28B 原始字节", e.raw.length==28, "len="+e.raw.length);
        check("WAV 体积估算 = 时长*32000+44", e.estimatedWavSize()==75*32000+44, "est="+e.estimatedWavSize());

        // 8. 已有完整扩展名的条目
        byte[] lp2 = new byte[4+28];
        com.cb08.recordcard.Protocol.writeBE32(lp2,0,1);
        byte[] nm2 = "note2026071-1629.wav".getBytes("US-ASCII");
        System.arraycopy(nm2,0,lp2,12,nm2.length);
        com.cb08.recordcard.FileEntry e2 = com.cb08.recordcard.FileEntry.parse(lp2,4);
        check("已含扩展名时不重复拼接", e2.candidates().get(0).equals("note2026071-1629.wav"), e2.candidates().toString());

        System.out.println("\n通过 " + pass + " / 失败 " + fail);
        if(fail>0) System.exit(1);
    }
}
