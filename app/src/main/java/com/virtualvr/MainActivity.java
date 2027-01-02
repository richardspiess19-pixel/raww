package com.virtualvr;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.graphics.*;
import android.hardware.*;
import android.hardware.Camera;
import java.nio.ByteBuffer;
import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.core.Delegate;
import com.google.mediapipe.tasks.components.containers.Landmark;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.net.*;
import java.util.*;

public class MainActivity extends Activity implements SensorEventListener {
    // nome; distância entre lentes (mm); tamanho por olho (mm); distorção k1, k2 (valores aproximados)
    static final String[] NOMES = {"VR Box 1.0", "VR Box 2.0", "VR Shinecon G04", "VR Shinecon G06E",
        "VR Shinecon G10", "Google Cardboard v1", "Google Cardboard v2", "BoboVR Z4", "Outro / genérico"};
    static final float[][] V = {{62,60,.22f,.10f},{63,63,.22f,.12f},{62,62,.20f,.10f},{63,64,.22f,.10f},
        {64,65,.18f,.08f},{60,55,.44f,.15f},{64,60,.34f,.20f},{63,65,.20f,.08f},{63,60,.20f,.10f}};

    private SharedPreferences prefs;
    private LinearLayout menu;
    private volatile Socket socket;
    private volatile int sessao;
    private boolean emVR;
    private volatile DataOutputStream saida;
    private Tela tela;
    private SensorManager sensores;
    private HandlerThread thread;
    private double yawZero = Double.NaN;
    private boolean soAcel;
    private volatile boolean virado;
    private float[] suaveCabeca;
    private final float[] grav = new float[3];
    private volatile float[] maos = {-.2f,-.3f,-.35f,1,0,0,0,0,0,0,0,0,0,1,0,0,0,
        .2f,-.3f,-.35f,1,0,0,0,0,0,0,0,0,0,1,0,0,0};
    private final float[][] suave = {{-.2f,-.3f,-.35f,1,0,0,0}, {.2f,-.3f,-.35f,1,0,0,0}};
    private final float[][] hist = new float[16][];
    private int hi, orientacaoCam = 90;
    private float focal = 500;
    private long ultimo;
    private final int[] px = new int[320 * 240];
    private final Bitmap foto = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888);
    private final Filtro[][] filtros = new Filtro[2][7];
    private final long[] visto = new long[2];
    private final float[] ultimoU = new float[2];

    // mantém a mesma mão entre os quadros; mão nova segue o lado da imagem
    private int escolher(float centro, long agora, boolean[] usada) {
        int h = centro < .5f ? 0 : 1;
        float melhor = .25f;
        for (int i = 0; i < 2; i++)
            if (agora - visto[i] < 500 && Math.abs(centro - ultimoU[i]) < melhor) { melhor = Math.abs(centro - ultimoU[i]); h = i; }
        if (usada[h]) h = 1 - h;
        usada[h] = true;
        return h;
    }
    private Camera cam;
    private volatile String status = "camera sem imagem";
    private HandlerThread camThread;
    private HandLandmarker hl;

    private void ligarMaos() {
        if (camThread != null || checkSelfPermission("android.permission.CAMERA") != 0) return;
        camThread = new HandlerThread("maos");
        camThread.start();
        new Handler(camThread.getLooper()).post(() -> {
            try {
                hl = criar(Delegate.CPU);
                cam = Camera.open(0);
                Camera.CameraInfo info = new Camera.CameraInfo();
                Camera.getCameraInfo(0, info);
                orientacaoCam = info.orientation;
                Camera.Parameters cp = cam.getParameters();
                cp.setPreviewSize(640, 480);
                List<int[]> fps = cp.getSupportedPreviewFpsRange();
                int[] rapido = fps.get(fps.size() - 1);
                cp.setPreviewFpsRange(rapido[0], rapido[1]);
                if (cp.getSupportedFocusModes().contains("continuous-video")) cp.setFocusMode("continuous-video");
                float fov = cp.getHorizontalViewAngle();
                if (fov < 40 || fov > 100) fov = 65;
                focal = (float) (320 / Math.tan(Math.toRadians(fov / 2)));
                cam.setParameters(cp);
                cam.setPreviewTexture(new SurfaceTexture(10));
                cam.addCallbackBuffer(new byte[460800]);
                cam.setPreviewCallbackWithBuffer((d, origem) -> { try { detectar(d); } catch (Throwable erro) { status = "erro: " + erro; } origem.addCallbackBuffer(d); });
                cam.startPreview();
            } catch (Exception x) {
                status = "erro: " + x;
                runOnUiThread(() -> Toast.makeText(this, "Mãos indisponíveis: " + x.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    private void desligarMaos() {
        if (camThread == null) return;
        new Handler(camThread.getLooper()).post(() -> {
            if (cam != null) { cam.setPreviewCallbackWithBuffer(null); cam.stopPreview(); cam.release(); cam = null; }
            if (hl != null) { hl.close(); hl = null; }
        });
        camThread.quitSafely();
        camThread = null;
    }

    static int lim(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }
    static float um(float v) { return v < 0 ? 0 : v > 1 ? 1 : v; }

    private HandLandmarker criar(Delegate onde) {
        return HandLandmarker.createFromOptions(this, HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("hand_landmarker.task").setDelegate(onde).build())
            .setRunningMode(RunningMode.VIDEO).setNumHands(2)
            .setMinHandDetectionConfidence(.3f).setMinHandPresenceConfidence(.3f).setMinTrackingConfidence(.3f).build());
    }

    // filtro One Euro: parado não treme, em movimento quase não atrasa
    static class Filtro {
        float x = Float.NaN, dx;
        static float alfa(float corte, float dt) { return 1 / (1 + 1 / (6.2832f * corte * dt)); }
        float f(float v, float dt, float minimo, float beta) {
            if (Float.isNaN(x)) { dx = 0; return x = v; }
            dx += alfa(1, dt) * ((v - x) / dt - dx);
            return x += alfa(minimo + beta * Math.abs(dx), dt) * (v - x);
        }
    }

    // vetor b→a em coordenadas da cabeça (x direita, y cima, z para trás)
    static float[] dif(List<Landmark> w, int a, int b) {
        return new float[]{w.get(a).x() - w.get(b).x(), w.get(b).y() - w.get(a).y(), w.get(b).z() - w.get(a).z()};
    }
    static float tam(float[] v) { return (float) Math.sqrt(v[0]*v[0] + v[1]*v[1] + v[2]*v[2]); }
    static float dist(List<Landmark> w, int a, int b) { return tam(dif(w, a, b)); }
    static float[] normal(float[] v) {
        float s = 0;
        for (float x : v) s += x * x;
        s = (float) Math.sqrt(s);
        if (s > 1e-6f) for (int i = 0; i < v.length; i++) v[i] /= s;
        return v;
    }
    static float[] quat(float[] x, float[] y, float[] z) {
        float t = x[0] + y[1] + z[2], s;
        if (t > 0) { s = (float) Math.sqrt(t + 1) * 2; return new float[]{s/4, (y[2]-z[1])/s, (z[0]-x[2])/s, (x[1]-y[0])/s}; }
        if (x[0] > y[1] && x[0] > z[2]) { s = (float) Math.sqrt(1+x[0]-y[1]-z[2]) * 2; return new float[]{(y[2]-z[1])/s, s/4, (y[0]+x[1])/s, (z[0]+x[2])/s}; }
        if (y[1] > z[2]) { s = (float) Math.sqrt(1+y[1]-x[0]-z[2]) * 2; return new float[]{(z[0]-x[2])/s, (y[0]+x[1])/s, s/4, (z[1]+y[2])/s}; }
        s = (float) Math.sqrt(1+z[2]-x[0]-y[1]) * 2;
        return new float[]{(x[1]-y[0])/s, (z[0]+x[2])/s, (z[1]+y[2])/s, s/4};
    }
    static float[] girar(float[] q, float x, float y, float z) {
        float[] p = mul(mul(q, new float[]{0, x, y, z}), new float[]{q[0], -q[1], -q[2], -q[3]});
        return new float[]{p[1], p[2], p[3]};
    }

    private void detectar(byte[] d) {
        float[] cabeca = hist[(hi - 5) & 15]; // cabeça no instante da foto (~50 ms atrás)
        if (hl == null || cabeca == null) return;
        boolean inverter = (orientacaoCam - ((virado ^ prefs.getBoolean("girarMundo", false)) ? 270 : 90) + 360) % 360 == 180;
        java.util.stream.IntStream.range(0, 240).parallel().forEach(y -> {
            for (int x = 0; x < 320; x++) {
                int i = y * 1280 + x * 2, k = y * 320 + x;
                int l = d[i] & 255, c = 307200 + y * 640 + x * 2;
                int v = (d[c] & 255) - 128, u = (d[c + 1] & 255) - 128;
                px[inverter ? 76799 - k : k] = 0xff000000 | lim(l + (359 * v >> 8)) << 16
                    | lim(l - (88 * u + 183 * v >> 8)) << 8 | lim(l + (454 * u >> 8));
            }
        });
        foto.setPixels(px, 0, 320, 0, 0, 320, 240);
        long agora = SystemClock.uptimeMillis();
        float dt = Math.max(.01f, Math.min(.2f, (agora - ultimo) / 1000f));
        ultimo = agora;
        HandLandmarkerResult res = hl.detectForVideo(new BitmapImageBuilder(foto).build(), agora);
        float[] velho = maos, novo = velho.clone();
        boolean[] usada = new boolean[2];
        for (int n = 0; n < res.landmarks().size(); n++) {
            List<NormalizedLandmark> m = res.landmarks().get(n);
            List<Landmark> w = res.worldLandmarks().get(n);
            float centro = (m.get(0).x() + m.get(9).x()) / 2;
            int h = escolher(centro, agora, usada);
            int b = h * 17;
            // profundidade: tamanho real da palma x tamanho na imagem (não muda ao girar a mão)
            float naImagem = 0, real = 0;
            for (int[] p : new int[][]{{0,5}, {0,17}, {5,17}, {0,9}}) {
                naImagem += Math.hypot((m.get(p[0]).x() - m.get(p[1]).x()) * 640, (m.get(p[0]).y() - m.get(p[1]).y()) * 480);
                real += Math.hypot(w.get(p[0]).x() - w.get(p[1]).x(), w.get(p[0]).y() - w.get(p[1]).y());
            }
            if (naImagem < 8) continue;
            float z = focal * real / naImagem;
            float u = (m.get(0).x() + m.get(5).x() + m.get(17).x()) / 3 * 640;
            float v = (m.get(0).y() + m.get(5).y() + m.get(17).y()) / 3 * 480;
            float[] frente = normal(dif(w, 9, 0)), cima = dif(w, 5, 17);
            float e = cima[0]*frente[0] + cima[1]*frente[1] + cima[2]*frente[2];
            for (int k = 0; k < 3; k++) cima[k] -= e * frente[k];
            normal(cima);
            float[] tras = {-frente[0], -frente[1], -frente[2]};
            float[] lado = {cima[1]*tras[2] - cima[2]*tras[1], cima[2]*tras[0] - cima[0]*tras[2], cima[0]*tras[1] - cima[1]*tras[0]};
            float[] q = quat(lado, cima, tras);
            float[] alvo = {(u - 320) * z / focal, (240 - v) * z / focal, -z, q[0], q[1], q[2], q[3]};
            Filtro[] fl = filtros[h];
            if (fl[0] == null || velho[b+12] == 0) for (int k = 0; k < 7; k++) fl[k] = new Filtro();
            else if (q[0]*fl[3].x + q[1]*fl[4].x + q[2]*fl[5].x + q[3]*fl[6].x < 0)
                for (int k = 3; k < 7; k++) alvo[k] = -alvo[k];
            for (int k = 0; k < 7; k++) novo[b+k] = fl[k].f(alvo[k], dt, k < 3 ? 1 : 1.5f, k < 3 ? 25 : 5);

            // gestos com histerese, para o botão não piscar
            int antes = (int) velho[b+7], botoes = 0;
            float gatilho = um((.065f - dist(w, 4, 8)) / .045f), abertura = 0;
            for (int ponta : new int[]{12, 16, 20}) abertura += dist(w, ponta, 0) / dist(w, ponta - 3, 0);
            float grip = um((1.75f - abertura / 3) / .6f), sx = 0, sy = 0;
            if (grip > .7f && dist(w, 8, 0) / dist(w, 5, 0) > 1.7f) { // apontando = analógico
                float[] ap = dif(w, 8, 5);
                float len = (float) Math.hypot(ap[0], ap[1]);
                if (len > .035f) { sx = ap[0] / len; sy = ap[1] / len; }
                gatilho = grip = 0;
            } else {
                if (gatilho > ((antes & 1) != 0 ? .5f : .8f)) botoes |= 1;
                if (grip > ((antes & 2) != 0 ? .4f : .7f)) botoes |= 2;
                if (grip < .5f) for (int k = 0; k < 3; k++)
                    if (dist(w, 4, 12 + 4 * k) < ((antes & 4 << k) != 0 ? .04f : .025f)) botoes |= 4 << k;
            }
            novo[b+7] = botoes; novo[b+8] = sx; novo[b+9] = sy;
            novo[b+10] = gatilho; novo[b+11] = grip; novo[b+12] = 1;
            visto[h] = agora; ultimoU[h] = centro;
            System.arraycopy(cabeca, 0, novo, b + 13, 4);
        }
        for (int h = 0; h < 2; h++) // segura 0,4 s; depois volta para o descanso, à vista
            if (!usada[h] && agora - visto[h] > 400)
                System.arraycopy(new float[]{h == 0 ? -.18f : .18f, -.22f, -.4f, 1,0,0,0, 0,0,0,0,0,0}, 0, novo, h * 17, 13);
        maos = novo;
        int soma = 0, total = 0;
        for (int i = 0; i < 307200; i += 97, total++) soma += d[i] & 255;
        int luz = soma / total;
        status = "maos detectadas: " + res.landmarks().size() + "  luz: " + luz
            + (luz < 40 ? "  (ESCURO OU CAMERA TAMPADA)" : "");
    }

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("vvr", 0);
        sensores = (SensorManager) getSystemService(SENSOR_SERVICE);
        requestPermissions(new String[]{"android.permission.CAMERA"}, 1);
        if (!prefs.contains("visor")) escolherVisor();
        else if (!prefs.contains("pol")) pedirPolegadas();
        else inicio("");
    }

    private void novoMenu(String titulo) {
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        getWindow().getDecorView().setSystemUiVisibility(0);
        menu = new LinearLayout(this);
        menu.setOrientation(LinearLayout.VERTICAL);
        menu.setPadding(48, 96, 48, 48);
        texto(titulo).setTextSize(22);
        ScrollView s = new ScrollView(this);
        s.addView(menu);
        setContentView(s);
    }
    private TextView texto(String t) { TextView v = new TextView(this); v.setText(t); menu.addView(v); return v; }
    private void botao(String t, Runnable r) {
        Button b = new Button(this); b.setText(t); b.setOnClickListener(v -> r.run()); menu.addView(b);
    }

    private void escolherVisor() {
        novoMenu("Qual é o seu visor VR?");
        for (int i = 0; i < NOMES.length; i++) {
            final int n = i;
            botao(NOMES[i], () -> { prefs.edit().putInt("visor", n).apply(); pedirPolegadas(); });
        }
    }

    private void pedirPolegadas() {
        novoMenu("Quantas polegadas tem o celular?");
        EditText e = new EditText(this);
        e.setHint("Ex.: 6.5");
        e.setInputType(8194);
        menu.addView(e);
        botao("Salvar", () -> {
            try {
                float p = Float.parseFloat(e.getText().toString().replace(',', '.'));
                if (p < 3.5f || p > 8) throw new NumberFormatException();
                prefs.edit().putFloat("pol", p).apply();
                inicio("");
            } catch (NumberFormatException x) { e.setError("Digite entre 3.5 e 8"); }
        });
    }

    private void inicio(String msg) {
        novoMenu("Virtual VR 10");
        String ip = prefs.getString("ip", "");
        texto(NOMES[prefs.getInt("visor", 8)] + " · " + prefs.getFloat("pol", 6) + " pol.");
        texto(sensores.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
            ? "Giroscópio detectado" : "Sem giroscópio: usando outros sensores");
        texto(msg);
        EditText e = new EditText(this);
        e.setHint("IP do PC");
        e.setText(ip);
        menu.addView(e);
        botao("Parear", () -> {
            prefs.edit().putString("ip", e.getText().toString().trim()).apply();
            inicio("Pareado.");
        });
        botao("Procurar PCs na rede", this::procurar);
        if (!ip.isEmpty()) botao("ABRIR VR", () -> abrir(ip));
        botao("Trocar visor / polegadas", this::escolherVisor);
        for (String[] g : new String[][]{{"girarMundo", "Girar mundo e mãos 180°"}, {"girarTela", "Girar tela 180°"}})
            botao(g[1] + (prefs.getBoolean(g[0], false) ? " (ligado)" : ""), () -> {
                prefs.edit().putBoolean(g[0], !prefs.getBoolean(g[0], false)).apply();
                inicio("");
            });
        if (checkSelfPermission("android.permission.CAMERA") != 0)
            botao("Permitir câmera (para as mãos)",
                () -> requestPermissions(new String[]{"android.permission.CAMERA"}, 1));
    }

    private void procurar() {
        LinearLayout destino = menu;
        TextView st = texto("Procurando...");
        new Thread(() -> {
            Set<String> achados = new HashSet<>();
            try (DatagramSocket ds = new DatagramSocket()) {
                ds.setBroadcast(true);
                ds.setSoTimeout(500);
                byte[] q = "VVR?".getBytes();
                List<InetAddress> alvos = new ArrayList<>();
                alvos.add(InetAddress.getByName("255.255.255.255"));
                for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces()))
                    for (InterfaceAddress a : n.getInterfaceAddresses()) {
                        if (a.getBroadcast() != null) alvos.add(a.getBroadcast());
                        if (!n.getName().contains("wlan") || !(a.getAddress() instanceof Inet4Address)) continue;
                        byte[] ip4 = a.getAddress().getAddress(); // roteador sem broadcast: tenta um por um
                        for (int i = 1; i < 255; i++) { ip4[3] = (byte) i; alvos.add(InetAddress.getByAddress(ip4)); }
                    }
                for (InetAddress a : alvos)
                    try { ds.send(new DatagramPacket(q, q.length, a, 9944)); } catch (IOException ignored) {}
                long fim = System.currentTimeMillis() + 3000;
                while (System.currentTimeMillis() < fim) {
                    DatagramPacket p = new DatagramPacket(new byte[256], 256);
                    try { ds.receive(p); } catch (SocketTimeoutException x) { continue; }
                    String nome = new String(p.getData(), 0, p.getLength()), ip = p.getAddress().getHostAddress();
                    if (nome.startsWith("VVR:") && achados.add(ip)) runOnUiThread(() -> {
                        if (menu != destino) return;
                        botao("Parear com " + nome.substring(4) + " (" + ip + ")", () -> {
                            prefs.edit().putString("ip", ip).apply();
                            inicio("Pareado.");
                        });
                    });
                }
                runOnUiThread(() -> st.setText(achados.isEmpty() ? "Nenhum PC. O SteamVR está aberto?" : "PCs encontrados:"));
            } catch (IOException x) { runOnUiThread(() -> st.setText("Erro: " + x.getMessage())); }
        }).start();
    }

    private void abrir(String ip) {
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(5894);
        tela = new Tela();
        tela.setOnClickListener(v -> yawZero = Double.NaN);
        setContentView(tela);
        ligarSensores();
        ligarMaos();
        emVR = true;
        int minha = ++sessao;
        Tela t = tela;
        new Thread(() -> {
            while (sessao == minha) { // tenta até o SteamVR abrir
                try (Socket s = new Socket()) {
                    s.setTcpNoDelay(true);
                    s.setReceiveBufferSize(65536);
                    s.connect(new InetSocketAddress(ip, 9945), 2000);
                    s.setSoTimeout(5000);
                    if (sessao != minha) return;
                    socket = s;
                    saida = new DataOutputStream(s.getOutputStream());
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    while (sessao == minha) {
                        int n = in.readInt();
                        if (n < 0 || n > 8_000_000) throw new IOException("quadro inválido");
                        if (n == 0) { t.mostrar(null); continue; }
                        byte[] j = new byte[n];
                        in.readFully(j);
                        t.mostrar(BitmapFactory.decodeByteArray(j, 0, n));
                    }
                } catch (IOException x) { /* tenta de novo */ }
                saida = null;
                t.mostrar(null);
                SystemClock.sleep(1000);
            }
        }).start();
    }

    @Override public void onRequestPermissionsResult(int c, String[] p, int[] r) {
        if (emVR) ligarMaos();
        else if (prefs.contains("visor") && prefs.contains("pol")) inicio("");
    }

    private void ligarSensores() {
        Sensor s = null;
        if (sensores.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null)
            s = sensores.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        if (s == null) s = sensores.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (s == null) s = sensores.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR);
        soAcel = s == null;
        if (soAcel) s = sensores.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (s == null) return;
        yawZero = Double.NaN;
        thread = new HandlerThread("sensor");
        thread.start();
        suaveCabeca = null;
        Handler fila = new Handler(thread.getLooper());
        sensores.registerListener(this, s, 11111, fila);
        Sensor acel = sensores.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (!soAcel && acel != null) sensores.registerListener(this, acel, 20000, fila);
    }

    static float[] mul(float[] a, float[] b) {
        return new float[]{a[0]*b[0]-a[1]*b[1]-a[2]*b[2]-a[3]*b[3], a[0]*b[1]+a[1]*b[0]+a[2]*b[3]-a[3]*b[2],
            a[0]*b[2]-a[1]*b[3]+a[2]*b[0]+a[3]*b[1], a[0]*b[3]+a[1]*b[2]-a[2]*b[1]+a[3]*b[0]};
    }

    @Override public void onSensorChanged(SensorEvent e) {
        if (e.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
            if (Math.abs(e.values[0]) > 5) virado = e.values[0] < 0;
            if (!soAcel) return;
        }
        float[] q = new float[4];
        if (soAcel) {
            for (int i = 0; i < 3; i++) grav[i] += .15f * (e.values[i] - grav[i]);
            float n = (float) Math.sqrt(grav[0]*grav[0] + grav[1]*grav[1] + grav[2]*grav[2]);
            if (n < 1) return;
            q = new float[]{1 + grav[2]/n, grav[1]/n, -grav[0]/n, 0};
            float m = (float) Math.sqrt(q[0]*q[0] + q[1]*q[1] + q[2]*q[2]);
            if (m < .01f) return;
            for (int i = 0; i < 4; i++) q[i] /= m;
        } else SensorManager.getQuaternionFromVector(q, e.values);
        float r = .70710678f;
        // mundo do Android -> mundo do SteamVR; celular deitado -> cabeça
        q = mul(mul(new float[]{r, -r, 0, 0}, q), new float[]{r, 0, 0, (virado ^ prefs.getBoolean("girarMundo", false)) ? r : -r});
        double yaw = Math.atan2(2 * (q[1]*q[3] + q[0]*q[2]), 1 - 2 * (q[1]*q[1] + q[2]*q[2]));
        if (Double.isNaN(yawZero) || soAcel) yawZero = yaw;
        q = mul(new float[]{(float) Math.cos(-yawZero / 2), 0, (float) Math.sin(-yawZero / 2), 0}, q);
        if (sensores.getDefaultSensor(Sensor.TYPE_GYROSCOPE) == null) {
            if (suaveCabeca == null) suaveCabeca = q.clone();
            float dot = 0;
            for (int i = 0; i < 4; i++) dot += q[i] * suaveCabeca[i];
            float ang = 2 * (float) Math.acos(Math.min(1, Math.abs(dot)));
            float a = Math.min(.4f, .02f + ang * ang * 6);
            for (int i = 0; i < 4; i++) suaveCabeca[i] += a * ((dot < 0 ? -q[i] : q[i]) - suaveCabeca[i]);
            q = normal(suaveCabeca).clone();
        }
        DataOutputStream o = saida;
        hist[hi++ & 15] = q;
        ByteBuffer bb = ByteBuffer.allocate(112);
        for (float v : q) bb.putFloat(v);
        float[] mm = maos;
        for (int h = 0; h < 2; h++) {
            int b = h * 17;
            float[] s = suave[h];
            float sinal = s[3]*mm[b+3] + s[4]*mm[b+4] + s[5]*mm[b+5] + s[6]*mm[b+6] < 0 ? -1 : 1;
            for (int k = 0; k < 7; k++) s[k] += .6f * ((k < 3 ? 1 : sinal) * mm[b+k] - s[k]);
            // mão visível fica parada no mundo quando a cabeça vira
            float[] cab = mm[b+12] > 0 ? Arrays.copyOfRange(mm, b + 13, b + 17) : q;
            for (float v : girar(cab, s[0], s[1], s[2])) bb.putFloat(v);
            for (float v : mul(cab, normal(new float[]{s[3], s[4], s[5], s[6]}))) bb.putFloat(v);
            for (int k = 7; k < 12; k++) bb.putFloat(mm[b+k]);
        }
        if (o != null) try { o.write(bb.array()); } catch (IOException ignored) {}
    }
    @Override public void onAccuracyChanged(Sensor s, int a) {}

    class Tela extends View {
        private volatile Bitmap quadro;
        private final Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
        private float zoom = prefs.getFloat("zoom", 1);
        Tela() { super(MainActivity.this); setBackgroundColor(Color.BLACK); }
        void mostrar(Bitmap b) { quadro = b; postInvalidate(); }
        void mudarZoom() {
            zoom = zoom > 1.25f ? .7f : zoom + .1f;
            prefs.edit().putFloat("zoom", zoom).apply();
            invalidate();
        }
        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if ((virado != (getWindowManager().getDefaultDisplay().getRotation() == Surface.ROTATION_270)) ^ prefs.getBoolean("girarTela", false)) c.rotate(180, w / 2f, h / 2f);
            Bitmap atual = quadro;
            if (atual == null) {
                p.setColor(Color.WHITE); p.setTextSize(40);
                c.drawText("Aguardando o SteamVR...", 60, h / 2f, p);
                return;
            }
            float[] v = V[prefs.getInt("visor", 8)];
            float ppm = (float) Math.hypot(w, h) / (prefs.getFloat("pol", 6) * 25.4f);
            float lado = Math.min(Math.min(v[1] * ppm, h), w / 2f) * zoom;
            for (int olho = 0; olho < 2; olho++) {
                float cx = w / 2f + (olho == 0 ? -1 : 1) * v[0] * ppm / 2;
                float[] m = new float[21 * 21 * 2];
                int i = 0;
                for (int y = 0; y <= 20; y++)
                    for (int x = 0; x <= 20; x++) {
                        float nx = x / 10f - 1, ny = y / 10f - 1, r2 = (nx*nx + ny*ny) / 2;
                        float k = 1 / (1 + v[2] * r2 + v[3] * r2 * r2);
                        m[i++] = cx + nx * k * lado / 2 * 1.1f;
                        m[i++] = h / 2f + ny * k * lado / 2 * 1.1f;
                    }
                c.save();
                c.clipRect(olho * w / 2, 0, (olho + 1) * w / 2, h);
                c.drawBitmapMesh(atual, 20, 20, m, 0, null, 0, p);
                c.restore();
            }
            p.setColor(Color.YELLOW); p.setTextSize(32);
            c.drawText(status, w / 2f - 180, h - 30, p);
        }
    }

    @Override public boolean onKeyDown(int k, KeyEvent e) {
        if (emVR && k == KeyEvent.KEYCODE_VOLUME_UP) { yawZero = Double.NaN; return true; }
        if (emVR && k == KeyEvent.KEYCODE_VOLUME_DOWN) { tela.mudarZoom(); return true; }
        return super.onKeyDown(k, e);
    }

    private void fechar() {
        sensores.unregisterListener(this);
        desligarMaos();
        sessao++;
        emVR = false;
        if (thread != null) { thread.quitSafely(); thread = null; }
        Socket s = socket;
        socket = null;
        saida = null;
        if (s != null) try { s.close(); } catch (IOException ignored) {}
    }
    @Override public void onBackPressed() {
        if (emVR) { fechar(); inicio(""); } else super.onBackPressed();
    }
    @Override protected void onStop() {
        if (emVR) { fechar(); inicio(""); }
        super.onStop();
    }
}
