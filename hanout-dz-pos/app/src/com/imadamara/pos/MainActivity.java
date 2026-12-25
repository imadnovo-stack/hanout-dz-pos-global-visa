package com.imadamara.pos;
import android.app.Activity;
import android.os.*;
import android.webkit.*;
import android.Manifest;
import android.content.*;
import android.content.pm.PackageManager;
import android.bluetooth.*;
import android.graphics.*;
import android.text.*;
import org.json.*;
import java.io.*;
import java.util.*;

public class MainActivity extends Activity {
    private WebView web;
    static MainActivity instance;
    private volatile String pendingScanTarget = "cart";
    private boolean scannerLaunching = false;
    private long scannerLaunchAt = 0;
    private final java.util.LinkedHashMap<String,JSONObject> btDevices=new java.util.LinkedHashMap<String,JSONObject>();
    private boolean btDiscovering=false;
    private final BroadcastReceiver btReceiver=new BroadcastReceiver(){
        @Override public void onReceive(Context ctx,Intent intent){
            String action=intent.getAction();
            try{
                if(BluetoothDevice.ACTION_FOUND.equals(action)){
                    BluetoothDevice d=intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    short rssi=intent.getShortExtra(BluetoothDevice.EXTRA_RSSI,(short)0);
                    if(d!=null){ putBtDevice(d,rssi); sendBtDevices(false); }
                }else if(BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)){
                    btDiscovering=false; sendBtDevices(true);
                }else if(BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)){
                    BluetoothDevice d=intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    int state=intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE,BluetoothDevice.BOND_NONE);
                    if(d!=null){
                        putBtDevice(d,(short)0); sendBtDevices(!btDiscovering);
                        String saved=getSharedPreferences("pos",MODE_PRIVATE).getString("printer","");
                        if(d.getAddress().equals(saved)){
                            if(state==BluetoothDevice.BOND_BONDED) btCallback("onBtChosen","paired");
                            else if(state==BluetoothDevice.BOND_NONE) btCallback("onBtChosen","pair_failed");
                        }
                    }
                }
            }catch(Exception ignored){}
        }
    };
    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    @Override protected void onCreate(Bundle b){
        super.onCreate(b);
        instance=this;
        // Camera permission is requested only when the user taps scan.
        web=new WebView(this);
        WebSettings s=web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE); // v1.27: never serve stale UI after update
        web.setWebChromeClient(new WebChromeClient(){
            @Override public void onPermissionRequest(PermissionRequest r){ r.grant(r.getResources()); }
            // JS alert/confirm/prompt do not appear in WebView without these handlers
            // (income PIN and debt payment silently did nothing on the phone).
            @Override public boolean onJsAlert(WebView v,String url,String msg,final JsResult res){
                new android.app.AlertDialog.Builder(MainActivity.this).setMessage(msg)
                    .setPositiveButton(android.R.string.ok,new DialogInterface.OnClickListener(){
                        public void onClick(DialogInterface d,int w){ res.confirm(); }})
                    .setOnCancelListener(new DialogInterface.OnCancelListener(){
                        public void onCancel(DialogInterface d){ res.cancel(); }}).show();
                return true;
            }
            @Override public boolean onJsConfirm(WebView v,String url,String msg,final JsResult res){
                new android.app.AlertDialog.Builder(MainActivity.this).setMessage(msg)
                    .setPositiveButton(android.R.string.ok,new DialogInterface.OnClickListener(){
                        public void onClick(DialogInterface d,int w){ res.confirm(); }})
                    .setNegativeButton(android.R.string.cancel,new DialogInterface.OnClickListener(){
                        public void onClick(DialogInterface d,int w){ res.cancel(); }})
                    .setOnCancelListener(new DialogInterface.OnCancelListener(){
                        public void onCancel(DialogInterface d){ res.cancel(); }}).show();
                return true;
            }
            @Override public boolean onJsPrompt(WebView v,String url,String msg,String def,final JsPromptResult res){
                final android.widget.EditText input=new android.widget.EditText(MainActivity.this);
                input.setText(def==null?"":def); input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER|android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
                new android.app.AlertDialog.Builder(MainActivity.this).setMessage(msg).setView(input)
                    .setPositiveButton(android.R.string.ok,new DialogInterface.OnClickListener(){
                        public void onClick(DialogInterface d,int w){ res.confirm(input.getText().toString()); }})
                    .setNegativeButton(android.R.string.cancel,new DialogInterface.OnClickListener(){
                        public void onClick(DialogInterface d,int w){ res.cancel(); }})
                    .setOnCancelListener(new DialogInterface.OnCancelListener(){
                        public void onCancel(DialogInterface d){ res.cancel(); }}).show();
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new PrinterBridge(),"AndroidPrinter");
        web.addJavascriptInterface(new AppBridge(),"AndroidApp");
        IntentFilter btFilter=new IntentFilter();
        btFilter.addAction(BluetoothDevice.ACTION_FOUND);
        btFilter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        btFilter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        registerReceiver(btReceiver,btFilter);
        setContentView(web);
        web.clearCache(true);
        web.loadUrl("file:///android_asset/index.html?v=28");
        onNewIntent(getIntent());
    }
    /** Live delivery of each barcode while the multi-scan camera stays open. */
    static void deliverMultiScan(final String target, final String code){
        final MainActivity a=instance; if(a==null||a.web==null) return;
        final String deliveryId=String.valueOf(System.nanoTime());
        final String js="window.onNativeScanMulti&&window.onNativeScanMulti("
            +JSONObject.quote(target==null?"add":target)+","+JSONObject.quote(code)+","+JSONObject.quote(deliveryId)+")";
        a.runOnUiThread(new Runnable(){ public void run(){
            a.web.evaluateJavascript(js,null);
            a.web.postDelayed(new Runnable(){ public void run(){ a.web.evaluateJavascript(js,null); }},500);
        }});
    }
    private void scanDiag(final String step,final String detail){
        runOnUiThread(new Runnable(){ public void run(){
            if(web!=null) web.evaluateJavascript("window.onScanDiag&&window.onScanDiag("
                +JSONObject.quote(step)+","+JSONObject.quote(detail==null?"":detail)+")",null);
        }});
    }
    private void launchScanner(){
        if(scannerLaunching){ scanDiag("launch_ignored","scanner already launching"); return; }
        scannerLaunching=true; scannerLaunchAt=System.currentTimeMillis();
        // Safety: never let a lost result lock the camera button forever.
        web.postDelayed(new Runnable(){ public void run(){
            if(scannerLaunching && System.currentTimeMillis()-scannerLaunchAt>=120000){
                scannerLaunching=false; scanDiag("launch_watchdog_reset","");
            }
        }},121000);
        scanDiag("launching_scanner",pendingScanTarget);
        try{
            Intent i = new Intent(MainActivity.this, ScannerActivity.class);
            i.putExtra("target", pendingScanTarget);
            startActivityForResult(i, 42);
        }catch(Throwable e){
            scannerLaunching=false;
            scanDiag("launch_failed",e.getClass().getSimpleName()+": "+e.getMessage());
            final String js="window.onNativeScan&&window.onNativeScan("
                + JSONObject.quote(pendingScanTarget) + ",null,"
                + JSONObject.quote("launch_failed:"+e.getClass().getSimpleName()+":"+e.getMessage()) + ","
                + JSONObject.quote(String.valueOf(System.nanoTime())) + ")";
            web.evaluateJavascript(js, null);
        }
    }
    @Override public void onRequestPermissionsResult(int requestCode,String[] perms,int[] res){
        super.onRequestPermissionsResult(requestCode,perms,res);
        if(requestCode==43){
            if(res.length>0&&res[0]==PackageManager.PERMISSION_GRANTED){ scanDiag("permission_granted",""); launchScanner(); }
            else {
                scannerLaunching=false;
                final String js="window.onNativeScan&&window.onNativeScan("
                    + JSONObject.quote(pendingScanTarget) + ",null,'permission',"
                    + JSONObject.quote(String.valueOf(System.nanoTime())) + ")";
                web.postDelayed(new Runnable(){ public void run(){ web.evaluateJavascript(js,null); }},150);
            }
        }
    }
    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data){
        super.onActivityResult(requestCode, resultCode, data);
        if(requestCode == 42){
            scannerLaunching=false;
            String code = data == null ? null : data.getStringExtra("barcode");
            String err = data == null ? "cancelled" : data.getStringExtra("error");
            String target = data == null ? null : data.getStringExtra("target");
            scanDiag("scanner_result","code="+(code!=null)+" err="+err+" result="+resultCode);
            if(target == null || target.length()==0) target = getSharedPreferences("pos",MODE_PRIVATE).getString("scan_target", pendingScanTarget);
            final String deliveryId = String.valueOf(System.nanoTime());
            final String js = "window.onNativeScan&&window.onNativeScan("
                + JSONObject.quote(target) + ","
                + (code == null ? "null" : JSONObject.quote(code)) + ","
                + (err == null ? "null" : JSONObject.quote(err)) + ","
                + JSONObject.quote(deliveryId) + ")";
            // Deliver after resume, retry once; JS ignores the duplicate delivery id.
            web.postDelayed(new Runnable(){ public void run(){
                web.evaluateJavascript(js, null);
            }}, 150);
            web.postDelayed(new Runnable(){ public void run(){
                web.evaluateJavascript(js, null);
            }}, 700);
        }
    }
    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent); setIntent(intent);
        try{
            android.net.Uri u=intent==null?null:intent.getData();
            if(u!=null&&"soukna".equals(u.getScheme())&&web!=null){
                final String js="window.onGoogleAuth&&window.onGoogleAuth("+JSONObject.quote(u.toString())+")";
                web.postDelayed(new Runnable(){ public void run(){ web.evaluateJavascript(js,null); }},300);
            }
        }catch(Exception ignored){}
    }
    @Override protected void onDestroy(){
        try{ BluetoothAdapter ad=BluetoothAdapter.getDefaultAdapter(); if(ad!=null) ad.cancelDiscovery(); }catch(Exception ignored){}
        try{ unregisterReceiver(btReceiver); }catch(Exception ignored){}
        if(instance==this) instance=null;
        super.onDestroy();
    }
    private String btType(BluetoothDevice d){
        try{
            BluetoothClass c=d.getBluetoothClass(); if(c==null) return "";
            int major=c.getMajorDeviceClass();
            if(major==BluetoothClass.Device.Major.IMAGING) return "printer/imaging";
            if(major==BluetoothClass.Device.Major.COMPUTER) return "computer";
            if(major==BluetoothClass.Device.Major.PHONE) return "phone";
            if(major==BluetoothClass.Device.Major.AUDIO_VIDEO) return "audio";
            if(major==BluetoothClass.Device.Major.PERIPHERAL) return "peripheral";
            if(major==BluetoothClass.Device.Major.WEARABLE) return "wearable";
            return "device";
        }catch(Exception e){ return ""; }
    }
    private void putBtDevice(BluetoothDevice d,short rssi){
        try{
            JSONObject o=new JSONObject();
            String name=null; try{ name=d.getName(); }catch(Exception ignored){}
            o.put("name",name==null||name.length()==0?"Bluetooth device":name);
            o.put("address",d.getAddress());
            o.put("bonded",d.getBondState()==BluetoothDevice.BOND_BONDED);
            o.put("type",btType(d));
            if(rssi!=0) o.put("rssi",(int)rssi);
            else if(btDevices.containsKey(d.getAddress()))
                o.put("rssi",btDevices.get(d.getAddress()).optInt("rssi",0));
            btDevices.put(d.getAddress(),o);
        }catch(Exception ignored){}
    }
    private void sendBtDevices(final boolean done){
        runOnUiThread(new Runnable(){ public void run(){
            try{
                JSONObject r=new JSONObject(); JSONArray arr=new JSONArray();
                for(JSONObject o: btDevices.values()) arr.put(o);
                r.put("devices",arr); r.put("done",done);
                r.put("saved",getSharedPreferences("pos",MODE_PRIVATE).getString("printer",""));
                web.evaluateJavascript("window.onBtDevices&&window.onBtDevices("+r.toString()+")",null);
            }catch(Exception ignored){}
        }});
    }
    private void btCallback(final String fn,final String msg){
        runOnUiThread(new Runnable(){ public void run(){
            web.evaluateJavascript("window."+fn+"&&window."+fn+"("+JSONObject.quote(msg)+")",null);
        }});
    }
    @Override public void onBackPressed(){ if(web!=null&&web.canGoBack()) web.goBack(); else super.onBackPressed(); }


    public class AppBridge {
        @JavascriptInterface public String sha256(String text){
            try{
                java.security.MessageDigest md=java.security.MessageDigest.getInstance("SHA-256");
                byte[] h=md.digest(text.getBytes("UTF-8"));
                StringBuilder sb=new StringBuilder();
                for(byte b: h) sb.append(String.format("%02x",b));
                return sb.toString();
            }catch(Exception e){ return ""; }
        }
        @JavascriptInterface public String bridgeInfo(){
            return "hanoutna-bridge-1.24 startScan,sha256,openUrl camPerm="
              +(checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED);
        }
        @JavascriptInterface public void startScan(String target){
            final String safeTarget=(target==null||target.trim().length()==0)?"cart":target.trim();
            runOnUiThread(new Runnable(){ public void run(){
                pendingScanTarget=safeTarget;
                getSharedPreferences("pos",MODE_PRIVATE).edit().putString("scan_target",pendingScanTarget).apply();
                scanDiag("bridge_ok",pendingScanTarget);
                if(scannerLaunching){ scanDiag("launch_ignored","scanner already active"); return; }
                if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED){
                    scanDiag("permission_request","");
                    requestPermissions(new String[]{Manifest.permission.CAMERA},43);
                    return;
                }
                scanDiag("permission_granted","");
                launchScanner();
            }});
        }
        @JavascriptInterface public void openUrl(String url){
            try{ startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))); }catch(Exception ignored){}
        }
    }

    private boolean btPermission(){
        java.util.List<String> need=new java.util.ArrayList<String>();
        if(Build.VERSION.SDK_INT>=31){
            if(checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)!=PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.BLUETOOTH_CONNECT);
            if(checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)!=PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.BLUETOOTH_SCAN);
        }else if(Build.VERSION.SDK_INT>=23 &&
           checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)!=PackageManager.PERMISSION_GRANTED){
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if(!need.isEmpty()){
            requestPermissions(need.toArray(new String[0]),2);
            return false;
        }
        return true;
    }
    private void callback(final String msg){
        runOnUiThread(new Runnable(){ public void run(){
            web.evaluateJavascript("window.onPrintResult&&window.onPrintResult("+JSONObject.quote(msg)+")",null);
        }});
    }

    public class PrinterBridge {
        @JavascriptInterface public String listPrinters(){
            try{
                if(!btPermission()) return "{\"error\":\"permission\"}";
                BluetoothAdapter ad=BluetoothAdapter.getDefaultAdapter();
                if(ad==null) return "{\"error\":\"no_bluetooth\"}";
                if(!ad.isEnabled()) return "{\"error\":\"bluetooth_off\"}";
                JSONArray arr=new JSONArray();
                for(BluetoothDevice d: ad.getBondedDevices()){
                    JSONObject o=new JSONObject();
                    o.put("name", d.getName()==null?"Bluetooth":d.getName());
                    o.put("address", d.getAddress());
                    arr.put(o);
                }
                JSONObject r=new JSONObject(); r.put("devices",arr);
                r.put("saved", getSharedPreferences("pos",MODE_PRIVATE).getString("printer",""));
                return r.toString();
            }catch(Exception e){ return "{\"error\":"+JSONObject.quote(String.valueOf(e.getMessage()))+"}"; }
        }
        @JavascriptInterface public String startDiscovery(){
            try{
                if(!btPermission()) return "{\"error\":\"permission\"}";
                BluetoothAdapter ad=BluetoothAdapter.getDefaultAdapter();
                if(ad==null) return "{\"error\":\"no_bluetooth\"}";
                if(!ad.isEnabled()) return "{\"error\":\"bluetooth_off\"}";
                btDevices.clear();
                for(BluetoothDevice d: ad.getBondedDevices()) putBtDevice(d,(short)0);
                sendBtDevices(false);
                if(ad.isDiscovering()) ad.cancelDiscovery();
                btDiscovering=ad.startDiscovery();
                if(!btDiscovering){ sendBtDevices(true); return "{\"error\":\"discovery_failed\"}"; }
                return "{\"ok\":true}";
            }catch(Exception e){ return "{\"error\":"+JSONObject.quote(String.valueOf(e.getMessage()))+"}"; }
        }
        @JavascriptInterface public void choosePrinter(final String address){
            getSharedPreferences("pos",MODE_PRIVATE).edit().putString("printer",address).apply();
            runOnUiThread(new Runnable(){ public void run(){
                try{
                    if(!btPermission()){ btCallback("onBtChosen","permission"); return; }
                    BluetoothAdapter ad=BluetoothAdapter.getDefaultAdapter();
                    if(ad==null||!ad.isEnabled()){ btCallback("onBtChosen","bluetooth_off"); return; }
                    ad.cancelDiscovery(); btDiscovering=false;
                    BluetoothDevice d=ad.getRemoteDevice(address);
                    if(d.getBondState()==BluetoothDevice.BOND_BONDED) btCallback("onBtChosen","paired");
                    else if(d.createBond()) btCallback("onBtChosen","pairing");
                    else btCallback("onBtChosen","pair_failed");
                }catch(Exception e){ btCallback("onBtChosen","error:"+(e.getMessage()==null?e.toString():e.getMessage())); }
            }});
        }
        @JavascriptInterface public void setPrinter(String address){
            getSharedPreferences("pos",MODE_PRIVATE).edit().putString("printer",address).apply();
        }
        @JavascriptInterface public void testPrint(final int widthMm){
            JSONObject o=new JSONObject();
            try{
                o.put("shop","POS DZ"); o.put("date",new java.util.Date().toString());
                o.put("total",0); o.put("pay","TEST"); o.put("test",true);
                o.put("items",new JSONArray());
            }catch(Exception ignored){}
            printReceipt(o.toString(),widthMm);
        }
        @JavascriptInterface public void printReceipt(final String json, final int widthMm){
            new Thread(new Runnable(){ public void run(){
                BluetoothSocket sock=null;
                try{
                    if(!btPermission()){ callback("permission"); return; }
                    String addr=getSharedPreferences("pos",MODE_PRIVATE).getString("printer","");
                    if(addr==null||addr.length()==0){ callback("no_printer"); return; }
                    BluetoothAdapter ad=BluetoothAdapter.getDefaultAdapter();
                    if(ad==null||!ad.isEnabled()){ callback("bluetooth_off"); return; }
                    ad.cancelDiscovery();
                    BluetoothDevice dev=ad.getRemoteDevice(addr);
                    try{
                        sock=dev.createRfcommSocketToServiceRecord(SPP);
                        sock.connect();
                    }catch(Exception first){
                        try{ if(sock!=null) sock.close(); }catch(Exception ignored){}
                        Thread.sleep(600);
                        sock=dev.createInsecureRfcommSocketToServiceRecord(SPP);
                        sock.connect();
                    }
                    OutputStream out=sock.getOutputStream();
                    Bitmap bmp=renderReceipt(new JSONObject(json), widthMm>=80?576:384);
                    out.write(new byte[]{0x1B,0x40});            // ESC @ init
                    out.write(new byte[]{0x1B,0x61,0x01});      // center
                    writeRaster(out,bmp);
                    out.write(new byte[]{0x1B,0x64,0x04});      // feed 4
                    out.write(new byte[]{0x1D,0x56,0x42,0x00}); // partial cut
                    out.flush();
                    Thread.sleep(400);
                    callback("ok");
                }catch(Exception e){
                    callback("error:"+(e.getMessage()==null?e.toString():e.getMessage()));
                }finally{
                    try{ if(sock!=null) sock.close(); }catch(Exception ignored){}
                }
            }}).start();
        }
    }

    // Receipt rendered as bitmap so Arabic letters stay joined/shaped.
    private Bitmap renderReceipt(JSONObject o,int width) throws Exception {
        List<String> lines=new ArrayList<String>();
        List<Float> sizes=new ArrayList<Float>();
        List<Boolean> bolds=new ArrayList<Boolean>();
        String shop=o.optString("shop","POS DZ");
        lines.add(shop); sizes.add(34f); bolds.add(true);
        lines.add(o.optString("date","")); sizes.add(22f); bolds.add(false);
        lines.add("--------------------------------"); sizes.add(22f); bolds.add(false);
        if(o.optBoolean("test")){
            lines.add("*** TEST PRINT ***"); sizes.add(28f); bolds.add(true);
            lines.add("اختبار الطباعة"); sizes.add(28f); bolds.add(true);
            lines.add("Bluetooth ESC/POS OK"); sizes.add(24f); bolds.add(false);
        }
        JSONArray items=o.optJSONArray("items");
        if(items!=null) for(int i=0;i<items.length();i++){
            JSONObject it=items.getJSONObject(i);
            double qty=it.optDouble("qty",1), price=it.optDouble("price",0);
            lines.add(it.optString("name","")); sizes.add(26f); bolds.add(false);
            lines.add(fmt(qty)+" x "+fmt(price)+" = "+fmt(qty*price)+" DA");
            sizes.add(24f); bolds.add(false);
        }
        lines.add("--------------------------------"); sizes.add(22f); bolds.add(false);
        lines.add("TOTAL: "+fmt(o.optDouble("total",0))+" DA"); sizes.add(32f); bolds.add(true);
        String pay=o.optString("pay","");
        if(pay.length()>0){ lines.add(pay+(o.optString("ref","").length()>0?"  Ref: "+o.optString("ref"):""));
            sizes.add(24f); bolds.add(false); }
        if(o.has("tendered")&&o.optDouble("tendered",0)>0){
            lines.add(fmt(o.optDouble("tendered",0))+" DA"); sizes.add(24f); bolds.add(false);
            lines.add("Change / الباقي: "+fmt(o.optDouble("change",0))+" DA");
            sizes.add(26f); bolds.add(true);
        }
        lines.add("شكراً / Merci / Thank you"); sizes.add(24f); bolds.add(false);

        int pad=8, textW=width-pad*2, height=pad*2;
        List<StaticLayout> layouts=new ArrayList<StaticLayout>();
        for(int i=0;i<lines.size();i++){
            TextPaint p=new TextPaint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(Color.BLACK); p.setTextSize(sizes.get(i));
            p.setTypeface(Typeface.create(Typeface.DEFAULT, bolds.get(i)?Typeface.BOLD:Typeface.NORMAL));
            StaticLayout sl=StaticLayout.Builder.obtain(lines.get(i),0,lines.get(i).length(),p,textW)
                .setAlignment(Layout.Alignment.ALIGN_CENTER).setLineSpacing(2f,1f).build();
            layouts.add(sl); height+=sl.getHeight()+4;
        }
        Bitmap bmp=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
        Canvas c=new Canvas(bmp); c.drawColor(Color.WHITE);
        int y=pad;
        for(StaticLayout sl: layouts){ c.save(); c.translate(pad,y); sl.draw(c); c.restore(); y+=sl.getHeight()+4; }
        return bmp;
    }
    private String fmt(double v){
        if(v==Math.floor(v)) return String.valueOf((long)v);
        return String.format(Locale.US,"%.2f",v);
    }
    // GS v 0 raster bit image, in chunks of 256 rows.
    private void writeRaster(OutputStream out,Bitmap bmp) throws Exception {
        int w=bmp.getWidth(), h=bmp.getHeight(), bytesPerRow=(w+7)/8;
        int[] px=new int[w];
        for(int y0=0;y0<h;y0+=256){
            int rows=Math.min(256,h-y0);
            out.write(new byte[]{0x1D,0x76,0x30,0x00,
                (byte)(bytesPerRow&0xFF),(byte)((bytesPerRow>>8)&0xFF),
                (byte)(rows&0xFF),(byte)((rows>>8)&0xFF)});
            byte[] buf=new byte[bytesPerRow*rows];
            for(int y=0;y<rows;y++){
                bmp.getPixels(px,0,w,0,y0+y,w,1);
                for(int x=0;x<w;x++){
                    int col=px[x];
                    int gray=(Color.red(col)*30+Color.green(col)*59+Color.blue(col)*11)/100;
                    if(gray<160) buf[y*bytesPerRow+x/8] |= (byte)(0x80>>(x%8));
                }
            }
            out.write(buf); out.flush();
        }
    }
}
