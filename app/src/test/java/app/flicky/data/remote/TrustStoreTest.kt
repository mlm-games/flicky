package app.flicky.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class TrustStoreTest {

    private val cf = CertificateFactory.getInstance("X.509")

    private fun cert(pem: String): X509Certificate =
        cf.generateCertificate(pem.byteInputStream()) as X509Certificate

    private fun defaultSystemIssuers(): Set<String> {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        return tmf.trustManagers
            .filterIsInstance<X509TrustManager>()
            .flatMap { it.acceptedIssuers.toList() }
            .mapTo(LinkedHashSet()) { it.subjectX500Principal.name }
    }

    @Test
    fun customCaAloneDoesNotIncludeSystemRoots() {
        val (_, trustManager) = buildTrustFromPem(CUSTOM_CA_PEM)

        val subjects = trustManager.acceptedIssuers.mapTo(LinkedHashSet()) { it.subjectX500Principal.name }
        assertEquals(1, subjects.size)
        assertTrue("Custom CA must be trusted", subjects.contains(cert(CUSTOM_CA_PEM).subjectX500Principal.name))
    }

    @Test
    fun systemPlusCustomCaAddsToSystemRoots() {
        val (_, trustManager) = buildTrustFromPem(CUSTOM_CA_PEM, includeSystemRoots = true)

        val subjects = trustManager.acceptedIssuers.mapTo(LinkedHashSet()) { it.subjectX500Principal.name }
        assertTrue("System trust anchors must be preserved", subjects.containsAll(defaultSystemIssuers()))
        assertTrue("Custom CA must be trusted", subjects.contains(cert(CUSTOM_CA_PEM).subjectX500Principal.name))
    }

    @Test
    fun chainSignedByCustomCaValidates() {
        val (_, trustManager) = buildTrustFromPem(CUSTOM_CA_PEM, includeSystemRoots = true)
        val chain = arrayOf(cert(CUSTOM_LEAF_PEM), cert(CUSTOM_CA_PEM))

        trustManager.checkServerTrusted(chain, "RSA")
    }

    @Test
    fun unknownCaIsRejected() {
        val (_, trustManager) = buildTrustFromPem(CUSTOM_CA_PEM, includeSystemRoots = true)

        try {
            trustManager.checkServerTrusted(arrayOf(cert(UNTRUSTED_CA_PEM)), "RSA")
            fail("An untrusted CA must be rejected")
        } catch (expected: CertificateException) {
            // expected
        }
    }

    @Test
    fun invalidPemIsRejected() {
        try {
            buildTrustFromPem("not a certificate")
            fail("Invalid PEM must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertEquals("CustomCA PEM is empty or invalid", expected.message)
        }
    }

    companion object {
        private const val CUSTOM_CA_PEM = """-----BEGIN CERTIFICATE-----
MIIDEDCCAfigAwIBAgIUb7iXW5Ee6NBc42QZKgvDwDhAlYowDQYJKoZIhvcNAQEL
BQAwIDEeMBwGA1UEAwwVRmxpY2t5IFRlc3QgQ3VzdG9tIENBMB4XDTI2MTIzMDAy
MDUyMFoXDTM2MTIyNzAyMDUyMFowIDEeMBwGA1UEAwwVRmxpY2t5IFRlc3QgQ3Vz
dG9tIENBMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAtwscnHwui21w
ZBOFIVlLbFReBiVRMJb5MJz1IjmN8h5srjaXu4XyvwB65eFMo7+PtYCOqRkQzFKH
K3z+w1PAcFXCvGA0p1vXfdpqsi+S+YmFh1GHsPHs47+nH/qTn6QaJMSgoxB96vuw
O/4gdmdpMVScWSkCWUcUFuIgHbG8SDo9XBVzS17mgk9RZJ24QSzQ/JgAI5pfcw0t
kQZdIhamnATw1Ehi0QpeoWLr3BjWv6eoJXiWmz2KxBXSaMxH4tdxyIrewjmyHBHP
kuEX/FlBQXVT9uVJ9npdSHBoI1IlUcyqjrECpFzGHcprnURfempAwFaPa3nQybgH
atEXqE14wQIDAQABo0IwQDAdBgNVHQ4EFgQUOywHZU8VRlHSaYBPDlxNSxEkGOgw
DwYDVR0TAQH/BAUwAwEB/zAOBgNVHQ8BAf8EBAMCAQYwDQYJKoZIhvcNAQELBQAD
ggEBAIfXtwL6BsllvywebES0GpPY9Qn+7EKYQ1JpUKxje49BHYDDNhWCaTKFLjjZ
SmK1Bpz8c7HTRgweY727Df8FQ5WGBJqXkSdtLO9qSRZPURE8GS+lhTGbHb+ThEng
mYT5z8myZBnJF0jKAOzYoptDGFyKPUr81nGg0pGDmHW/L3jNDIJLeJ+KjTfBfSB/
q3obb/7umsPV5wZM1C2zdrkQQn73cvHy13ejf6QviGEweimSzHTf2gMz+tGB+IWf
5RjjSfF4dJMqh/CIDmI3PRieXckd4mDD8LaMNpwngJ6FKOAwD41fH7lJl0PD5Yko
aAPDR6d1m6Z8BB1zwmDvcRcjeGo=
-----END CERTIFICATE-----"""

        private const val CUSTOM_LEAF_PEM = """-----BEGIN CERTIFICATE-----
MIIDFzCCAf+gAwIBAgIUbg0Z70kgX6CChwrscEb0Jkq1i5QwDQYJKoZIhvcNAQEL
BQAwIDEeMBwGA1UEAwwVRmxpY2t5IFRlc3QgQ3VzdG9tIENBMB4XDTI2MTIzMDAy
MDUyMFoXDTM2MTIyNzAyMDUyMFowHDEaMBgGA1UEAwwRcmVwby5leGFtcGxlLnRl
c3QwggEiMA0GCSqGSIb3DQEBAQUAA4IBDwAwggEKAoIBAQCsHXnZg9CDvrseLFO3
0BFJmCcwd1ylUp7abkTigGWytZTuANLZmJf7GqxNRsWMXIIzskQk1pIoi6wJj37t
9O4qAgPCnDFLo5hukJ1ZV4qVy01crUn0gFzSCqofnTtGl4sexY4K62n3ixiez2+8
4Tc+0kaFdSmNP9uFVqPYnnEj3bJN7KyJtTjacTAOvYMBgfkgxlZBfPOCYJAp0M5y
SP7EK4I0j6x9YyEmYxnVNB3I4u6u4IiIPqNps2P/nZeDK7/AeAwGcvdKpimIKOUm
PBaQJhUUUSnuodhynGiFKlBzj685c1v678X+kYprdvmCVvNAmerm4OFWLwiu4FfC
JFQXAgMBAAGjTTBLMBwGA1UdEQQVMBOCEXJlcG8uZXhhbXBsZS50ZXN0MAkGA1Ud
EwQCMAAwEwYDVR0lBAwwCgYIKwYBBQUHAwEwCwYDVR0PBAQDAgWgMA0GCSqGSIb3
DQEBCwUAA4IBAQAdfjGehmm8nsNLUKccqgJGopHEhi3n+IFRmHo++AxjMHyL6FR6
Z58HBZRWmUBivO3zCnFjra2ofgjcWXEbhMom8nojWo6XwNg5BByr8Pz0+edG/6Ob
n4VARh2wSpGT5UoNY9SVMfMIHGiMizuWVVbHRLzxlQBKnFj/r49j3ltNLh8nwcY/
QAQ8MxYSC8Pl0wTf1aKuuGwynSxJXN5sAWgrr2w/28rl36GtwGaxA/FGcf+2aFbH
NWBdE2xAUD2UW2LuG/L2VF2fnzYecGKq834hYGsK2kT6noiTbTgaGXJISZCA1OmE
wYjzraHJCBU6Wf5OWbPyE3hM2qzIZlqo90jt
-----END CERTIFICATE-----"""

        private const val UNTRUSTED_CA_PEM = """-----BEGIN CERTIFICATE-----
MIIDFjCCAf6gAwIBAgIUJH/NOQyNm8nmkYcqjPrf+RGKSRMwDQYJKoZIhvcNAQEL
BQAwIzEhMB8GA1UEAwwYRmxpY2t5IFRlc3QgVW50cnVzdGVkIENBMB4XDTI2MTIz
MDAyMDUyMFoXDTM2MTIyNzAyMDUyMFowIzEhMB8GA1UEAwwYRmxpY2t5IFRlc3Qg
VW50cnVzdGVkIENBMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAvbGL
9h461ZLWot0KPZRfflIWYUVbv8laBsCnNz0/O26fCdyHIcw9MaqR1YF3Zfd06xzo
Rq6v7r/TLc+Ri+YWRTlSkj9vFe7THnwlgetrYWu4374AtJKEOXRNxBKzBe6L4m97
zuCtMkL7qM/NQk0K7QzOfmCwZE2r0BDM8CW1YFR5xFaFa5if18dpqglCUTgWJvLf
1BCRfxOQ8Sgs4KQIY0Gzs7JL+t6iiN0LLoqK2IqKcLiztC1orl0A2V2l8Y3axQH/
LHpN2DPXoKtSM2js4g9U94cAcQgiALj8NCwKvIkAFVOQIOfyTgF5ViKJaxNk58sV
cmCjb6JGevmbpxJibwIDAQABo0IwQDAdBgNVHQ4EFgQUv1HWZsjLRK7nEu/rHUoQ
yqlU+BAwDwYDVR0TAQH/BAUwAwEB/zAOBgNVHQ8BAf8EBAMCAQYwDQYJKoZIhvcN
AQELBQADggEBACXa2gR2X26K1qY0LqK9QRN6cw+6qKa/aFFfpJ47GLMyXyaH9GV5
IMua9lQ1b9GZLUBp7NmM+makmVoDOL+Y+GGI+2e8/oYrp2hUpn/Uq4bgnibG/axU
vOS7pFj9/EjbCddIATO08Usq897aWKp9nP36qPK110jy2gAyoTrfLtSPhbFNMZ5P
ln14bY+RTG2e2snqzTkC3rCUUgpO2whXzAqhBJ6X3zm0l7QvCmXoT5Gzon3GxThF
bD8rsFD/zDuPXibsbHZ1k1I9D+tl/VWM6XM2eCD41mw1UuWWexygc0rvP+QtoYF+
4iLAyQJXHTJiYuY6NeEAll/AhftAR69FS60=
-----END CERTIFICATE-----"""
    }
}
