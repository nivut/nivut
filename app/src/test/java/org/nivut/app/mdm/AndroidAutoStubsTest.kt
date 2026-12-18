package org.nivut.app.mdm

import android.content.pm.ApplicationInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * — stubs de Android Auto. Lo que se prueba es lo que decide si Nivut protege un
 * paquete o lo trata como a cualquier otro: la huella del certificado y la huella del
 * archivo. Lo que toca Android (leer la firma instalada, ocultar/des-ocultar) no corre en
 * la JVM; eso va en las pruebas en equipo de las instrucciones.
 */
class AndroidAutoStubsTest {

    /** Certificado REAL de los stubs, sacado de META-INF/STUB.RSA de aa-stub-maps.apk. */
    private val certNuestro: ByteArray = Base64.getDecoder().decode(
            "MIIECjCCAnKgAwIBAgIJAPLDIbwIX0u/MA0GCSqGSIb3DQEBDAUAMDIxDjAMBgNVBAoTBU5pdnV0MSAwHgYDVQQDExdOaXZ1" +
            "dCBBbmRyb2lkIEF1dG8gc3R1YjAgFw0yNjEyMTcyMTMyNTBaGA8yMTI2MTEyMzIxMzI1MFowMjEOMAwGA1UEChMFTml2dXQx" +
            "IDAeBgNVBAMTF05pdnV0IEFuZHJvaWQgQXV0byBzdHViMIIBojANBgkqhkiG9w0BAQEFAAOCAY8AMIIBigKCAYEAoje0GIqw" +
            "uYvirahCd5RnY9WsnlTIMEGdm6/EEBD61s7Up1ogVY4zvEaInH/nsKdC5wqd1pQyI2P3yeyYrjwFb+KqUjOi5dfGx9xfzSL4" +
            "Pv1zUyW+blMd4zs2iXHPOTUnwQkdq6VRFohzKge4hrb9yP7sqejoPc+CNgJvYWqFuROyP13HSJWxApkUw3FRsa4hq23ldrb5" +
            "EW4B+dja8CLSium2njkD3gApZMfDO6jbs/2N7sjvrYf51dUmvbovjVlIhzfJRcjc83TbudFmfkSLfLiINyVVGfS4Y6PaOO++" +
            "Pm/KRhRST3/7XwWBbBJSgMbSzMY/064E25b7LoqBZTBHMRHniV1sdFT4MnEKFvFtIIRzWvJ1Xqi0m1iVplx93pFcaVZe/Zog" +
            "Nh634tJYggdNq1dS1IJow7CsK7lB+pqovGzLKMU/HLrhZiDihJfB/15L2rkopyRLDaBOcEgpxU1loXcYvlg4dVl0rHnTRTCp" +
            "1V6W6VK4KhVvDRyDHM7rwAVtAgMBAAGjITAfMB0GA1UdDgQWBBTeXHh5E62nyTEtO8wPH52M1lmx5TANBgkqhkiG9w0BAQwF" +
            "AAOCAYEALjkKXvH2Yau2ZOaH+YsqNcfb2w8RHYFTVmYCrYuC7F1P10+ccYH0zpPxUlvJLQMLjCnMdaaib7iwNOkQdqWyN9cq" +
            "OO6Po19ST2++US/iGP2p6XxT0bXpcWIRbT4igLB3lUOAJbW0WsJ9yeRU2LoxUfMqLolu9bhpyczcjqdFkSteuXDKneRw2KMk" +
            "pSOITbzUN1HqiJJ3VUv/05a2l8G+cKQSHegqF3SECSwqw2T7f9qJJY2I8B0nYDwNoiGQ6Zq8CAvMQ8AfRVr1ZHV/bIirYrjF" +
            "TlV0EooLCDXdk0Gjgp7lQsrXQXHsB5FahBQwtiwrFJMVLHMzWG0P107qWH7PAUhK7F7VUIPJbXKV1ywRM6gzoakkFs5LS40e" +
            "UyfsmJRmtgISdSoWUaPwQ9nodL/fyiDG7tatPq3T1SJEgbPDHLWU66w8js8OWvMCa/2DWi8czGUJ4lQI6Jr3ARdHJMDYy8dS" +
            "1y5gWW1Vi0+1r4+e2IXJEECd3IP61F3fxbvT1EHF"
    )

    /**
     * Control negativo: la clave de PRUEBA pública de Android (CN=Android,
     * android@android.com), con la que está firmado el stub de Maps de la comunidad
     * (aa4mg / rik-shaw/aa-stubs). Cualquiera la tiene: nunca tiene que contar como nuestra.
     */
    private val certPruebaAndroid: ByteArray = Base64.getDecoder().decode(
            "MIIEqDCCA5CgAwIBAgIJAJNurL4H8gHfMA0GCSqGSIb3DQEBBQUAMIGUMQswCQYDVQQGEwJVUzETMBEGA1UECBMKQ2FsaWZv" +
            "cm5pYTEWMBQGA1UEBxMNTW91bnRhaW4gVmlldzEQMA4GA1UEChMHQW5kcm9pZDEQMA4GA1UECxMHQW5kcm9pZDEQMA4GA1UE" +
            "AxMHQW5kcm9pZDEiMCAGCSqGSIb3DQEJARYTYW5kcm9pZEBhbmRyb2lkLmNvbTAeFw0wODAyMjkwMTMzNDZaFw0zNTA3MTcw" +
            "MTMzNDZaMIGUMQswCQYDVQQGEwJVUzETMBEGA1UECBMKQ2FsaWZvcm5pYTEWMBQGA1UEBxMNTW91bnRhaW4gVmlldzEQMA4G" +
            "A1UEChMHQW5kcm9pZDEQMA4GA1UECxMHQW5kcm9pZDEQMA4GA1UEAxMHQW5kcm9pZDEiMCAGCSqGSIb3DQEJARYTYW5kcm9p" +
            "ZEBhbmRyb2lkLmNvbTCCASAwDQYJKoZIhvcNAQEBBQADggENADCCAQgCggEBANaTGQTexgskse3HYuDZ2CU+Ps1s6x3i/waM" +
            "qOi8qM1r03hupwqnbOYOuw+ZNVn/2T53qUPn6D1LZLjk/qLT5lbx4meoG7+yMLV4wgRDvkxyGLhG9SEVhvA4oU6Jwr44f46+" +
            "z4/Kw9oe4zDJ6pPQp8PcSvNQIg1QCAcy4ICXF+5qBTNZ5qaU7Cyz8oSgpGbIepTYOzEJOmc3Li9kEsBubULxWBjf/gOBzAzU" +
            "RNps3cO4JFgZSAGzJWQTT7/emMkod0jb9WdqVA2BVMi7yge54kdVMxHEa5r3b97szI5p58ii0I54JiCUP5lyfTwE/nKZHZnf" +
            "m644oLIXf6MdW2r+6R8CAQOjgfwwgfkwHQYDVR0OBBYEFEhZAFY9JyxGrhGGBaR0GawJyowRMIHJBgNVHSMEgcEwgb6AFEhZ" +
            "AFY9JyxGrhGGBaR0GawJyowRoYGapIGXMIGUMQswCQYDVQQGEwJVUzETMBEGA1UECBMKQ2FsaWZvcm5pYTEWMBQGA1UEBxMN" +
            "TW91bnRhaW4gVmlldzEQMA4GA1UEChMHQW5kcm9pZDEQMA4GA1UECxMHQW5kcm9pZDEQMA4GA1UEAxMHQW5kcm9pZDEiMCAG" +
            "CSqGSIb3DQEJARYTYW5kcm9pZEBhbmRyb2lkLmNvbYIJAJNurL4H8gHfMAwGA1UdEwQFMAMBAf8wDQYJKoZIhvcNAQEFBQAD" +
            "ggEBAHqvlozrUMRBBVEY0NqrrwFbinZaJ6cVosK0TyIUFf/azgMJWr+kLfcHCHJsIGnlw27drgQAvilFLAhLwn62oX6snb4Y" +
            "LCBOsVMR9FXYJLZW2+TcIkCRLXWG/oiVHQGo/rWuWkJgU134NDEFJCJGjDbiLCpe+ZTWHdcwauTJ9pUbo8EvHRkU3cYfGmLa" +
            "Lfgn9gP+pWA7LFQNvXwBnDa6sppCccEX31I828XzgXpJ4O+mDL1/dBd+ek8ZPUP0IgdyZm5MTYPhvVqGCHzzTy3sIeJFymwr" +
            "sBbmg2OAUNLEMO6nwmocSdN2ClirfxqCzJOLSDE4QyS9BAH6EhY6UFcOaE0="
    )

    @Test
    fun laHuellaFijadaEsLaDelCertificadoReal_yConElFormatoDeApksigner() {
        // Si alguien regenera los stubs (clave nueva) y no actualiza CERT_SHA256, esto
        // no lo detecta — para eso está tools/aa_stubs/check_stubs.py —, pero sí prueba
        // que sha256Hex produce EXACTAMENTE lo que imprime `apksigner --print-certs`
        // sobre el certificado de verdad, que es de donde sale el valor fijado.
        val huella = AndroidAutoStubs.sha256Hex(certNuestro)
        assertEquals("ce1c9bd0dd39101d92a0880f402e19f416219f355c076f08f88d366434e57d44", huella)
        assertTrue(huella in AndroidAutoStubs.CERT_SHA256)
    }

    @Test
    fun reconoceSoloNuestraFirma() {
        val nuestra = AndroidAutoStubs.sha256Hex(certNuestro)
        val prueba = AndroidAutoStubs.sha256Hex(certPruebaAndroid)
        assertEquals("a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc", prueba)

        assertTrue(AndroidAutoStubs.esCertificadoDeStub(listOf(nuestra)))
        assertTrue(AndroidAutoStubs.esCertificadoDeStub(listOf(nuestra.uppercase())))
        // El stub de la comunidad NO es nuestro, aunque se llame igual.
        assertFalse(AndroidAutoStubs.esCertificadoDeStub(listOf(prueba)))
        // Firmado por nosotros Y por otro: no cuenta (todos los firmantes tienen que ser nuestros).
        assertFalse(AndroidAutoStubs.esCertificadoDeStub(listOf(nuestra, prueba)))
        // Sin firmas (no se pudo leer): no cuenta.
        assertFalse(AndroidAutoStubs.esCertificadoDeStub(emptyList()))
    }

    @Test
    fun laTiendaReconoceLosStubsPorPaqueteYHuellaExacta() {
        val maps = AndroidAutoStubs.APK_SHA256.getValue(AndroidAutoStubs.PKG_MAPS)
        val google = AndroidAutoStubs.APK_SHA256.getValue(AndroidAutoStubs.PKG_GOOGLE_APP)

        assertTrue(AndroidAutoStubs.esEntradaDeStub(AndroidAutoStubs.PKG_MAPS, maps))
        assertTrue(AndroidAutoStubs.esEntradaDeStub(AndroidAutoStubs.PKG_GOOGLE_APP, google))
        // Como la guarda el panel a mano: con espacios y en mayúsculas.
        assertTrue(AndroidAutoStubs.esEntradaDeStub(AndroidAutoStubs.PKG_MAPS, "  " + maps.uppercase() + " "))

        // Huellas cruzadas: el archivo de un stub bajo el nombre del otro no vale.
        assertFalse(AndroidAutoStubs.esEntradaDeStub(AndroidAutoStubs.PKG_MAPS, google))
        assertFalse(AndroidAutoStubs.esEntradaDeStub(AndroidAutoStubs.PKG_GOOGLE_APP, maps))
        // La Maps REAL bajo su nombre (cualquier otra huella): necesita permiso como siempre.
        assertFalse(AndroidAutoStubs.esEntradaDeStub(AndroidAutoStubs.PKG_MAPS, "0".repeat(64)))
        // Sin huella cargada: no.
        assertFalse(AndroidAutoStubs.esEntradaDeStub(AndroidAutoStubs.PKG_MAPS, null))
        assertFalse(AndroidAutoStubs.esEntradaDeStub(AndroidAutoStubs.PKG_MAPS, ""))
        // Otro paquete con la huella de un stub: no.
        assertFalse(AndroidAutoStubs.esEntradaDeStub("com.waze", maps))
    }

    @Test
    fun laTiendaDiceSiLaAppRealImpideElStub() {
        val instalada = ApplicationInfo.FLAG_INSTALLED
        val sistema = ApplicationInfo.FLAG_SYSTEM
        val actualizada = ApplicationInfo.FLAG_UPDATED_SYSTEM_APP

        // Nuestro stub ya instalado: nada lo impide (reinstalarlo es inofensivo).
        assertNull(AndroidAutoStubs.impedimento(instalada, esNuestro = true))
        // La Maps real como app común, oculta o no (el caso del celular del dueño).
        assertEquals(
            AndroidAutoStubs.Impedimento.APP_REAL_INSTALADA,
            AndroidAutoStubs.impedimento(instalada, esNuestro = false)
        )
        // De fábrica: tal cual, actualizada desde Play Store, o "desinstalada" para el
        // usuario (sin FLAG_INSTALLED, pero la copia del sistema sigue ahí).
        for (flags in listOf(sistema or instalada, sistema or actualizada or instalada, sistema)) {
            assertEquals(
                AndroidAutoStubs.Impedimento.APP_REAL_DE_FABRICA,
                AndroidAutoStubs.impedimento(flags, esNuestro = false)
            )
        }
        // Una app común desinstalada que conservó sus datos: ya no ocupa el nombre.
        assertNull(AndroidAutoStubs.impedimento(0, esNuestro = false))
    }

    @Test
    fun soloDosPaquetes_yNingunoEsWazeNiNivut() {
        assertEquals(
            setOf("com.google.android.apps.maps", "com.google.android.googlequicksearchbox"),
            AndroidAutoStubs.PACKAGES
        )
        assertEquals(AndroidAutoStubs.PACKAGES, AndroidAutoStubs.APK_SHA256.keys)
    }

    @Test
    fun compatibilidadAndroidAutoYPlanDeStubsSinDesinstalarReales() {
        assertTrue(AndroidAutoStubs.isCompatible(28, hasGms = true))
        assertTrue(AndroidAutoStubs.isCompatible(34, hasGms = true))
        assertFalse(AndroidAutoStubs.isCompatible(27, hasGms = true))
        assertFalse(AndroidAutoStubs.isCompatible(33, hasGms = false))

        assertEquals(
            AndroidAutoStubs.StubPlanAction.ALREADY_STUB,
            AndroidAutoStubs.planStubAction(isStubInstalled = true, impediment = null)
        )
        assertEquals(
            AndroidAutoStubs.StubPlanAction.INSTALL_STUB,
            AndroidAutoStubs.planStubAction(isStubInstalled = false, impediment = null)
        )
        assertEquals(
            AndroidAutoStubs.StubPlanAction.BLOCKED_BY_REAL_USER_APP,
            AndroidAutoStubs.planStubAction(isStubInstalled = false, impediment = AndroidAutoStubs.Impedimento.APP_REAL_INSTALADA)
        )
        assertEquals(
            AndroidAutoStubs.StubPlanAction.BLOCKED_BY_REAL_SYSTEM_APP,
            AndroidAutoStubs.planStubAction(isStubInstalled = false, impediment = AndroidAutoStubs.Impedimento.APP_REAL_DE_FABRICA)
        )
    }
}
