package espelhatela;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.os.Build;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.Arrays;

/**
 * Tela do aparelho para o Vision quando o screencap e o screenrecord do Android nao entregam imagem
 * (terminais de pagamento como o PAX A930 bloqueiam esses programas, mas deixam o app_process rodar).
 *
 *   app_process / espelhatela.Tela [maxLado] [qualidade] [intervaloMs]
 *
 * Captura pela mesma API interna que o screencap usa (SurfaceControl.screenshot, por reflexao, como o
 * scrcpy) e escreve na saida padrao, em binario, um registro por quadro que mudou:
 *   "VJPG" + tamanho (int, big-endian) + JPEG
 *   "VERR" + tamanho + texto UTF-8 (quando nao da para capturar; o processo termina em seguida)
 */
public final class Tela {
    public static void main(String[] args) throws Exception {
        int maxLado = args.length > 0 ? Integer.parseInt(args[0]) : 960;
        int qualidade = args.length > 1 ? Integer.parseInt(args[1]) : 70;
        int intervalo = args.length > 2 ? Integer.parseInt(args[2]) : 150;
        OutputStream out = new BufferedOutputStream(new FileOutputStream(FileDescriptor.out), 1 << 16);
        byte[] anterior = null;
        while (true) {
            byte[] jpeg;
            try {
                jpeg = quadro(maxLado, qualidade);
            } catch (Throwable t) {
                Throwable causa = t.getCause() != null ? t.getCause() : t;
                escreve(out, "VERR", ("nao consegui capturar a tela (Android " + Build.VERSION.RELEASE + ", API "
                        + Build.VERSION.SDK_INT + "): " + causa).getBytes("UTF-8"));
                return;
            }
            if (anterior == null || !Arrays.equals(anterior, jpeg)) {  // tela parada: nao manda de novo
                escreve(out, "VJPG", jpeg);
                anterior = jpeg;
            }
            Thread.sleep(intervalo);
        }
    }

    private static void escreve(OutputStream out, String tipo, byte[] dados) throws Exception {
        out.write(tipo.getBytes("US-ASCII"));
        int n = dados.length;
        out.write(new byte[]{(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n});
        out.write(dados);
        out.flush();
    }

    private static byte[] quadro(int maxLado, int qualidade) throws Exception {
        int[] tela = tela();  // largura, altura (ja na orientacao atual) e rotacao
        Bitmap b = captura(tela[0], tela[1], tela[2]);
        if (b == null) {
            throw new Exception("SurfaceControl.screenshot devolveu nada");
        }
        if (b.getConfig() != Bitmap.Config.ARGB_8888) {
            Bitmap c = b.copy(Bitmap.Config.ARGB_8888, false);  // Android 9+: bitmap de hardware nao comprime
            b.recycle();
            b = c;
        }
        float k = Math.min(1f, maxLado / (float) Math.max(b.getWidth(), b.getHeight()));
        if (k < 1f) {
            Bitmap r = Bitmap.createScaledBitmap(b, Math.max(2, Math.round(b.getWidth() * k)), Math.max(2, Math.round(b.getHeight() * k)), true);
            b.recycle();
            b = r;
        }
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream(1 << 16);
        b.compress(Bitmap.CompressFormat.JPEG, qualidade, jpeg);
        b.recycle();
        return jpeg.toByteArray();
    }

    /** Largura e altura logicas (orientacao atual) e rotacao do display 0. */
    private static int[] tela() throws Exception {
        Class<?> c = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Object dmg = c.getMethod("getInstance").invoke(null);
        Object info = c.getMethod("getDisplayInfo", int.class).invoke(dmg, 0);
        Class<?> ic = info.getClass();
        return new int[]{ic.getField("logicalWidth").getInt(info), ic.getField("logicalHeight").getInt(info),
                ic.getField("rotation").getInt(info)};
    }

    private static Method assinatura;  // a que funcionou neste aparelho (a primeira chamada descobre)

    /** SurfaceControl.screenshot pela assinatura que esta versao do Android tem (cada fabricante pode variar). */
    private static Bitmap captura(int w, int h, int rotacao) throws Exception {
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        boolean deitada = rotacao == 1 || rotacao == 3;
        int nw = deitada ? h : w, nh = deitada ? w : h;
        Object[][] tentativas = {  // Android 9 a 11 primeiro se for o caso; depois 4.3 a 8.1
            {new Class<?>[]{Rect.class, int.class, int.class, int.class}, new Object[]{new Rect(), w, h, rotacao}},
            {new Class<?>[]{int.class, int.class}, new Object[]{nw, nh}},
            {new Class<?>[]{Rect.class, int.class, int.class, int.class, int.class, boolean.class, int.class},
                new Object[]{new Rect(), nw, nh, 0, Integer.MAX_VALUE, false, 0}},
        };
        if (Build.VERSION.SDK_INT < 28) {
            Object[] t = tentativas[0];
            tentativas[0] = tentativas[1];
            tentativas[1] = t;
        }
        Bitmap b = null;
        Exception ultimo = null;
        for (Object[] t : tentativas) {
            Class<?>[] tipos = (Class<?>[]) t[0];
            Method m;
            try {
                m = assinatura != null ? assinatura : sc.getMethod("screenshot", tipos);
            } catch (NoSuchMethodException e) {
                ultimo = e;
                continue;
            }
            if (assinatura != null && !Arrays.equals(assinatura.getParameterTypes(), tipos)) {
                continue;
            }
            b = (Bitmap) m.invoke(null, (Object[]) t[1]);
            if (b != null) {
                assinatura = m;
                break;
            }
        }
        if (b == null) {
            if (ultimo != null && assinatura == null) {
                throw new Exception("nenhuma versao de SurfaceControl.screenshot neste Android", ultimo);
            }
            return null;
        }
        if (assinatura.getParameterTypes().length == 4 || rotacao == 0) {
            return b;  // a de 4 argumentos ja gira; sem rotacao nao ha o que girar
        }
        Bitmap natural = b;
        Bitmap girada = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(girada);
        Matrix mx = new Matrix();
        mx.postTranslate(-nw / 2f, -nh / 2f);
        mx.postRotate(360 - rotacao * 90);
        mx.postTranslate(w / 2f, h / 2f);
        cv.drawBitmap(natural, mx, null);
        natural.recycle();
        return girada;
    }
}
