package app.eddy.browser.browser.sites

/**
 * What Eddy knows about YouTube, kept out of the generic browser plumbing on purpose: every browser
 * feature lives in [app.eddy.browser.browser.WebViewFactory], and the site data that has to change
 * when the site changes sits here. Nothing in this file runs on another origin.
 */
internal object YouTubeAds {
    /** Origins the script is registered for. */
    val ORIGINS = setOf("https://*.youtube.com", "https://www.youtube-nocookie.com")

    /**
     * YouTube streams ads from the same hosts as videos, so request blocking cannot catch them. This strips
     * the ad fields from player responses before the player reads them, and drops promoted entries from the
     * reel (Shorts) feed the way uBlock Origin's json-prune rules do. The whole entry goes, not only
     * `adClientParams.isAd`: the mobile app keeps drawing its "Sponsored" chrome as soon as `adClientParams`
     * exists, and an emptied item would still take a place in the "1 of N" counter and in snap scrolling.
     * Ads that still get through are muted and fast-forwarded: seeking past them would skip the video too
     * when the ad is stitched into the stream. A second ad can reuse the player slot with a fresh video
     * element; the remembered element is restored before the new one is recorded, otherwise it would stay
     * muted and fast-forwarded on its own.
     */
    const val SCRIPT =
        "(function(){var K=['adPlacements','adSlots','playerAds'];" +
            "function e(o){var a=o.entries;if(!a||!a.length||!a.splice)return;" +
            "for(var j=a.length-1;j>=0;j--){var c=a[j]&&a[j].command&&a[j].command.reelWatchEndpoint;" +
            "if(c&&c.adClientParams&&c.adClientParams.isAd)a.splice(j,1)}}" +
            "function p(o){if(!o||typeof o!='object')return o;" +
            "for(var i=0;i<K.length;i++)delete o[K[i]];" +
            "if(o.playerResponse)p(o.playerResponse);e(o);" +
            "if(o.reelWatchSequenceResponse)e(o.reelWatchSequenceResponse);return o}" +
            "var jp=JSON.parse;JSON.parse=function(){return p(jp.apply(this,arguments))};" +
            "var rj=Response.prototype.json;Response.prototype.json=function(){return rj.apply(this,arguments).then(p)};" +
            "var r;try{Object.defineProperty(window,'ytInitialPlayerResponse',{configurable:true,get:function(){return r},set:function(v){r=p(v)}})}catch(e){}" +
            "var s=null;function u(){if(s){s.v.muted=s.m;s.v.playbackRate=s.r;s=null}}" +
            "setInterval(function(){var v=document.querySelector('.ad-showing video');" +
            "if(!v)return u();if(s&&s.v!==v)u();" +
            "if(!s)s={v:v,m:v.muted,r:v.playbackRate};v.muted=true;v.playbackRate=16;" +
            "var b=document.querySelector('.ytp-skip-ad-button,.ytp-ad-skip-button-modern,.ytp-ad-skip-button');if(b)b.click()},300)})()"
}
