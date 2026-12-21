package dev.shell.textbelt;

import android.app.Activity;
import android.os.Bundle;
import android.text.InputType;
import android.widget.*;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.*;

public final class MainActivity extends Activity {
    private static final String BASE="https://textbelt.com";
    private static final String FREE_KEY="textbelt";
    private static final String TEST_KEY="textbelt_test";
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final Set<String> testTextIds=ConcurrentHashMap.newKeySet();
    private EditText phone,message,textId;
    private CheckBox consent;
    private TextView output;
    private Button quota,test,send,status;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        ScrollView scroll=new ScrollView(this);
        LinearLayout root=new LinearLayout(this); root.setOrientation(1);
        int p=dp(16); root.setPadding(p,p,p,p); scroll.addView(root);
        TextView title=new TextView(this); title.setText("Textbelt 免费短信"); title.setTextSize(24); root.addView(title);
        TextView note=new TextView(this);
        note.setText("固定使用官网公开免费 Key：textbelt。额度按服务器实时返回为准；本应用不假定它是个人额度或全球共享额度。");
        root.addView(note);
        quota=button(root,"查询免费额度",()->run("查询额度…",()->request("GET","/quota/"+FREE_KEY,null)));
        label(root,"接收者手机号");
        phone=edit(root,"国际格式，例如 +86…",InputType.TYPE_CLASS_PHONE);
        label(root,"短信正文");
        message=edit(root,"短信内容",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        message.setMinLines(3);
        test=button(root,"无消耗验证 API（模拟，不发送）",()->testApi());
        TextView testNote=new TextView(this);
        testNote.setText("测试模式只验证 Textbelt API 是否接受请求。不会发送短信，也不测试号码、运营商线路或实际送达。测试响应即使 success=true 并带 textId，也只是模拟回执；该 ID 不可查询投递状态。");
        root.addView(testNote);
        consent=new CheckBox(this);
        consent.setText("我确认接收者已同意接收此短信");
        root.addView(consent);
        send=button(root,"使用免费 Key 发送真实短信",()->sendSms());
        label(root,"真实短信 textId");
        textId=edit(root,"只使用真实发送返回的 textId",InputType.TYPE_CLASS_TEXT);
        status=button(root,"查询真实短信状态",()->{
            String id=textId.getText().toString().trim();
            if(testTextIds.contains(id)||id.equals("-1")){
                show("这是 textbelt_test 测试请求返回的 ID。测试模式没有发送短信，此 ID 不能查询投递状态。请使用真实发送返回的 textId。");
                return;
            }
            if(!id.matches("[A-Za-z0-9_-]+")){
                show("请输入真实短信发送请求返回的 textId。测试模式 ID 不可查询。");
                return;
            }
            run("查询真实短信状态…",()->request("GET","/status/"+id,null));
        });
        TextView privacy=new TextView(this);
        privacy.setText("隐私：不读取 SIM、通讯录或短信，不保存输入内容。请求直接发送给 Textbelt；服务方能处理请求 IP、收件号码和正文。发送号码由 Textbelt 提供，不是本机 SIM。隐藏本机号码不等于对服务商匿名。周期性短信须标明发送者并提供 STOP 退订方式。");
        root.addView(privacy);
        output=new TextView(this); output.setTextIsSelectable(true); output.setText("尚未请求"); root.addView(output);
        setContentView(scroll);
    }

    private void testApi(){
        final String n=phone.getText().toString().trim();
        final String enteredMessage=message.getText().toString().trim();
        final String m=enteredMessage.isEmpty()
                ? "Textbelt API validation test; no SMS will be sent."
                : enteredMessage;
        if(n.isEmpty()){show("请先填写目标号码。测试模式只验证 API，不会向号码发送短信。");return;}
        textId.setText("");
        run("正在执行模拟 API 验证（不会发送短信）…",()->{
            String raw=request("POST","/text",form("phone",n,"message",m,"key",TEST_KEY));
            return explainTestResult(raw);
        });
    }

    private String explainTestResult(String raw){
        int split=raw.indexOf('\n');
        if(split<0)return raw+"\n\n这是测试模式，不会发送真实短信。";
        try{
            JSONObject json=new JSONObject(raw.substring(split+1));
            if(json.optBoolean("success")){
                if(!json.isNull("textId")){
                    String id=String.valueOf(json.get("textId"));
                    testTextIds.add(id);
                }
                return raw+"\n\n【测试模式】Textbelt 接受了模拟请求。这不是短信发送成功：没有短信发出，号码和运营商线路均未被实际测试。该响应的 textId 是测试 ID，不应查询 /status。";
            }
            return raw+"\n\n【测试模式】API 拒绝了模拟请求。请检查上方 error。没有发送短信，也未消耗免费短信额度。";
        }catch(Exception e){
            return raw+"\n\n【测试模式】本次只验证 API，不发送短信，也不产生可查询的投递状态。";
        }
    }

    private void sendSms(){
        final String n=phone.getText().toString().trim();
        final String m=message.getText().toString().trim();
        if(n.isEmpty()||m.isEmpty()){show("请填写号码和正文");return;}
        if(!consent.isChecked()){show("请先确认接收者同意");return;}
        textId.setText("");
        run("正在提交真实短信…",()->explainRealSend(request("POST","/text",form("phone",n,"message",m,"key",FREE_KEY))));
    }

    private String explainRealSend(String raw){
        int split=raw.indexOf('\n');
        if(split<0)return raw;
        try{
            JSONObject json=new JSONObject(raw.substring(split+1));
            if(json.optBoolean("success")){
                String id=json.isNull("textId")?"":String.valueOf(json.get("textId"));
                if(!id.isEmpty())runOnUiThread(()->textId.setText(id));
                return raw+"\n\n【真实发送】Textbelt 已接受真实短信请求，但 success=true 不是送达确认。请使用上方自动填入的 textId 查询状态；只有状态 DELIVERED 才代表运营商报告已送达，FAILED 表示投递失败。";
            }
            return raw+"\n\n【真实发送】Textbelt 没有接受发送请求。请根据 error 字段处理；本次未获得真实短信 textId。";
        }catch(Exception e){return raw;}
    }

    private void run(String loading,Task task){
        busy(true);show(loading);
        worker.execute(()->{
            String result;
            try{result=task.run();}catch(Exception e){result="请求失败："+e;}
            final String r=result;
            runOnUiThread(()->{show(r);busy(false);});
        });
    }

    private String request(String method,String path,String body)throws Exception{
        HttpURLConnection c=(HttpURLConnection)new URL(BASE+path).openConnection();
        try{
            c.setRequestMethod(method);c.setConnectTimeout(15000);c.setReadTimeout(20000);
            c.setRequestProperty("Accept","application/json");
            if(body!=null){
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type","application/x-www-form-urlencoded; charset=UTF-8");
                try(OutputStream o=c.getOutputStream()){o.write(body.getBytes(StandardCharsets.UTF_8));}
            }
            int code=c.getResponseCode();
            InputStream in=code<400?c.getInputStream():c.getErrorStream();
            ByteArrayOutputStream b=new ByteArrayOutputStream();
            if(in!=null){try(InputStream x=in){byte[] buf=new byte[4096];int n;while((n=x.read(buf))!=-1)b.write(buf,0,n);}}
            String s=b.toString("UTF-8");
            try{return "HTTP "+code+"\n"+new JSONObject(s).toString(2);}
            catch(Exception e){return "HTTP "+code+"\n"+s;}
        }finally{c.disconnect();}
    }

    private static String form(String... a)throws Exception{
        StringBuilder b=new StringBuilder();
        for(int i=0;i<a.length;i+=2){
            if(i>0)b.append('&');
            b.append(URLEncoder.encode(a[i],"UTF-8")).append('=').append(URLEncoder.encode(a[i+1],"UTF-8"));
        }
        return b.toString();
    }
    private void busy(boolean b){quota.setEnabled(!b);test.setEnabled(!b);send.setEnabled(!b);status.setEnabled(!b);}
    private void show(String s){output.setText(s);}
    private Button button(LinearLayout l,String s,Runnable r){
        Button b=new Button(this);b.setText(s);b.setOnClickListener(v->r.run());
        l.addView(b,new LinearLayout.LayoutParams(-1,-2));return b;
    }
    private void label(LinearLayout l,String s){TextView t=new TextView(this);t.setText(s);t.setTextSize(16);l.addView(t);}
    private EditText edit(LinearLayout l,String hint,int type){
        EditText e=new EditText(this);e.setHint(hint);e.setInputType(type);
        l.addView(e,new LinearLayout.LayoutParams(-1,-2));return e;
    }
    private int dp(int v){return (int)(v*getResources().getDisplayMetrics().density);}
    @Override protected void onDestroy(){worker.shutdownNow();super.onDestroy();}
    interface Task{String run()throws Exception;}
}
