package com.nuvio.tv.core.server

import android.content.Context
import com.nuvio.tv.R
import com.nuvio.tv.core.util.withAppLocale
import fi.iki.elonen.NanoHTTPD
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

/**
 * Guards the `/api/` routes of a phone-setup page the TV serves on the home network.
 *
 * Every request to `/api/` must carry the six-digit [pin] shown on the TV in the
 * `X-Meowio-Pin` header. The QR code carries the PIN in the URL fragment (browsers never send
 * the fragment over the network), and [injectInto] adds a small script to the page that sends
 * it with every API call, or asks for it when the page was opened by typing the address.
 *
 * A request with no PIN is refused without counting. Too many wrong PINs lock the API until the
 * page is opened again on the TV, which makes a new PIN.
 *
 * The custom header also stops other websites from posting to the TV from a browser on the same
 * network: browsers will not send it cross-origin without a CORS preflight, which these servers
 * never approve.
 */
class LocalServerPinGuard(val pin: String = newPin()) {

    private val failedAttempts = AtomicInteger(0)

    /** Returns a refusal for an unauthorized API request, or null when the request may go on. */
    fun refusal(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response? {
        if (!session.uri.startsWith("/api/")) return null
        if (failedAttempts.get() >= MAX_ATTEMPTS) return json(NanoHTTPD.Response.Status.FORBIDDEN, "locked")
        val given = session.headers[HEADER].orEmpty().trim()
        if (given.isEmpty()) return json(NanoHTTPD.Response.Status.UNAUTHORIZED, "pin")
        if (!MessageDigest.isEqual(given.toByteArray(), pin.toByteArray())) {
            failedAttempts.incrementAndGet()
            return json(NanoHTTPD.Response.Status.UNAUTHORIZED, "pin")
        }
        return null
    }

    /** The address to put in the QR code: the PIN rides in the fragment, never sent over the network. */
    fun qrUrl(baseUrl: String): String = "${baseUrl.trimEnd('/')}/#pin=$pin"

    /** Adds the script that sends the PIN with every API call to [html]. */
    fun injectInto(context: Context?, html: String): String {
        val strings = context?.withAppLocale()
        val script = pinScript(
            ask = strings?.getString(R.string.web_pin_prompt) ?: "Enter the PIN shown on your TV",
            wrong = strings?.getString(R.string.backup_web_pin_wrong) ?: "That PIN does not match the one on your TV.",
            locked = strings?.getString(R.string.web_pin_locked)
                ?: "Too many wrong PINs. Close and reopen this page on your TV to get a new PIN."
        )
        val headIndex = html.indexOf("<head>", ignoreCase = true)
        return if (headIndex >= 0) {
            val insertAt = headIndex + "<head>".length
            html.substring(0, insertAt) + script + html.substring(insertAt)
        } else {
            script + html
        }
    }

    private fun json(status: NanoHTTPD.Response.Status, state: String): NanoHTTPD.Response =
        NanoHTTPD.newFixedLengthResponse(status, "application/json; charset=utf-8", """{"status":"$state"}""")

    companion object {
        const val HEADER = "x-meowio-pin"
        private const val MAX_ATTEMPTS = 10

        /** A fresh six-digit PIN for one session of a setup page. */
        fun newPin(): String = (SecureRandom().nextInt(900_000) + 100_000).toString()

        private fun String.js(): String = buildString {
            append('"')
            for (ch in this@js) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '<' -> append("\\u003c")
                    '>' -> append("\\u003e")
                    '&' -> append("\\u0026")
                    ' ' -> append("\\u2028")
                    ' ' -> append("\\u2029")
                    else -> append(ch)
                }
            }
            append('"')
        }

        internal fun pinScript(ask: String, wrong: String, locked: String): String = """
<script>
(function(){
  var KEY='meowio-pin', memo='';
  var fromLink=new URLSearchParams(location.hash.slice(1)).get('pin');
  function getPin(){try{return sessionStorage.getItem(KEY)||memo}catch(e){return memo}}
  function setPin(v){memo=v;try{sessionStorage.setItem(KEY,v)}catch(e){}}
  if(fromLink){setPin(fromLink.trim());try{history.replaceState(null,'',location.pathname+location.search)}catch(e){}}
  var ASK=${ask.js()}, WRONG=${wrong.js()}, LOCKED=${locked.js()};
  var asking=null, lockedShown=false;
  function askPin(message){
    if(!asking){asking=new Promise(function(resolve){setTimeout(function(){var v=window.prompt(message,'');asking=null;resolve(v)},0)})}
    return asking;
  }
  var realFetch=window.fetch.bind(window);
  function isApi(input){
    try{var u=new URL(typeof input==='string'?input:input.url,location.href);return u.origin===location.origin&&u.pathname.indexOf('/api/')===0}catch(e){return false}
  }
  window.fetch=async function(input,init){
    if(!isApi(input))return realFetch(input,init);
    var response;
    for(var attempt=0;attempt<4;attempt++){
      var options=Object.assign({},init||{});
      // The PIN prompt can outlast the page's own request timeout; retries run without it.
      if(attempt>0)delete options.signal;
      var headers=new Headers(options.headers||(typeof input!=='string'&&input.headers)||{});
      headers.set('X-Meowio-Pin',getPin());
      options.headers=headers;
      response=await realFetch(input,options);
      if(response.status===403){
        var state=null;try{state=(await response.clone().json()).status}catch(e){}
        if(state==='locked'){if(!lockedShown){lockedShown=true;window.alert(LOCKED)}return response}
        return response;
      }
      if(response.status!==401)return response;
      var entered=await askPin(attempt===0&&!getPin()?ASK:WRONG);
      if(entered===null||entered===undefined)return response;
      setPin(String(entered).trim());
    }
    return response;
  };
})();
</script>
"""
    }
}
