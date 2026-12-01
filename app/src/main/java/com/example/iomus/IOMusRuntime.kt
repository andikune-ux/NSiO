package com.example.iomus

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class IOMusTrack(val id:String,val url:String,val title:String,val artist:String="",val thumbnailUrl:String="",val durationMs:Long=0L)
data class IOMusSearchResult(val id:String,val url:String,val title:String,val subtitle:String,val thumbnailUrl:String,val kind:String,val durationMs:Long=0L)
data class IOMusPlaylist(val id:String,val name:String,val tracks:List<IOMusTrack>)
data class IOMusState(
    val query:String="",val searchType:String="SONGS",val results:List<IOMusSearchResult> = emptyList(),
    val isSearching:Boolean=false,val isResolving:Boolean=false,val error:String?=null,
    val playlists:List<IOMusPlaylist> = emptyList(),val queue:List<IOMusTrack> = emptyList(),val queueIndex:Int=-1,
    val currentTrack:IOMusTrack?=null,val isPlaying:Boolean=false,val currentPositionMs:Long=0L,
    val durationMs:Long=0L,val volume:Float=0.8f,val shuffleEnabled:Boolean=false,val repeatMode:Int=Player.REPEAT_MODE_OFF
)

/** Separate audio engine; audio focus is not requested so Android mixes it with NSiO video. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
object IOMusRuntime {
    private const val TAG="NSiO.iOMus"
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val mutableState=MutableStateFlow(IOMusState())
    val state:StateFlow<IOMusState> = mutableState.asStateFlow()
    @Volatile private var initialized=false
    private lateinit var appContext:Context
    private lateinit var prefs:android.content.SharedPreferences
    private var player:ExoPlayer?=null
    private var retryTrackId:String?=null

    fun initialize(context:Context){
        if(initialized)return
        synchronized(this){
            if(initialized)return
            appContext=context.applicationContext
            prefs=appContext.getSharedPreferences("nsio_iomus",Context.MODE_PRIVATE)
            val volume=prefs.getFloat("volume",0.8f).coerceIn(0f,1f)
            val streamHttpFactory=DefaultHttpDataSource.Factory()
                .setUserAgent("Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 Chrome/128.0 Mobile Safari/537.36 NSiO")
                .setAllowCrossProtocolRedirects(true)
            val streamDataFactory=DefaultDataSource.Factory(appContext,streamHttpFactory)
            player=ExoPlayer.Builder(appContext)
                .setMediaSourceFactory(DefaultMediaSourceFactory(streamDataFactory))
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .build().apply{
                setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),false)
                this.volume=volume
                addListener(object:Player.Listener{
                    override fun onIsPlayingChanged(isPlaying:Boolean){mutableState.value=mutableState.value.copy(isPlaying=isPlaying)}
                    override fun onPlaybackStateChanged(playbackState:Int){
                        mutableState.value=mutableState.value.copy(durationMs=duration.takeIf{it>0L}?:mutableState.value.durationMs)
                        if(playbackState==Player.STATE_READY)retryTrackId=null
                        if(playbackState==Player.STATE_ENDED)scope.launch{advanceAfterEnd()}
                    }
                    override fun onPlayerError(error:androidx.media3.common.PlaybackException){
                        Log.w(TAG,"Playback iOMus gagal",error)
                        val track=mutableState.value.currentTrack
                        val index=mutableState.value.queueIndex
                        if(track!=null&&retryTrackId!=track.id){
                            retryTrackId=track.id
                            NewPipeMusicExtractor.invalidate(track.url)
                            mutableState.value=mutableState.value.copy(isPlaying=false,isResolving=true,error=null)
                            scope.launch{delay(450L);resolveAndPlay(track,index)}
                        }else{
                            mutableState.value=mutableState.value.copy(isPlaying=false,isResolving=false,error="Musik gagal diputar setelah alamat stream diperbarui.")
                            IOMusPlaybackService.stop(appContext)
                        }
                    }
                })
            }
            val playlists=decodePlaylists(prefs.getString("playlists",null))
            val queue=decodeTracks(prefs.getString("queue",null))
            val savedIndex=prefs.getInt("queue_index",if(queue.isNotEmpty())0 else -1).coerceIn(-1,queue.lastIndex)
            mutableState.value=mutableState.value.copy(playlists=playlists,queue=queue,queueIndex=savedIndex,currentTrack=queue.getOrNull(savedIndex),volume=volume)
            initialized=true
            scope.launch{while(true){player?.let{p->mutableState.value=mutableState.value.copy(currentPositionMs=p.currentPosition.coerceAtLeast(0L),durationMs=p.duration.takeIf{it>0L}?:mutableState.value.durationMs,isPlaying=p.isPlaying)};delay(500L)}}
        }
    }
    fun player():ExoPlayer?=player
    fun updateQuery(q:String){mutableState.value=mutableState.value.copy(query=q)}
    fun search(query:String=mutableState.value.query,type:String=mutableState.value.searchType){
        val q=query.trim();if(q.isBlank())return
        val cached=readSearchCache(q,type)
        mutableState.value=mutableState.value.copy(query=q,searchType=type,results=cached?:mutableState.value.results,isSearching=true,error=null)
        scope.launch{runCatching{withContext(Dispatchers.IO){NewPipeMusicExtractor.search(q,type)}}.onSuccess{persistSearchCache(q,type,it);mutableState.value=mutableState.value.copy(results=it,isSearching=false)}.onFailure{e->Log.w(TAG,"Search gagal",e);mutableState.value=mutableState.value.copy(isSearching=false,error=e.message?.take(160)?:"Pencarian musik gagal.")}}
    }
    fun selectSearchType(type:String){if(type==mutableState.value.searchType)return;mutableState.value=mutableState.value.copy(searchType=type);if(mutableState.value.query.isNotBlank())search(type=type)}
    fun openSearchResult(result:IOMusSearchResult){
        when(result.kind){
            "STREAM"->playTrack(IOMusTrack(result.id,result.url,result.title,result.subtitle.takeUnless{it=="Lagu"}.orEmpty(),result.thumbnailUrl,result.durationMs))
            "PLAYLIST"->openRemotePlaylist(result.url,result.title)
            "CHANNEL"->search(result.title,"SONGS")
            else->search(result.title,"SONGS")
        }
    }
    private fun openRemotePlaylist(url:String,title:String){
        mutableState.value=mutableState.value.copy(isSearching=true,error=null)
        scope.launch{runCatching{withContext(Dispatchers.IO){NewPipeMusicExtractor.loadPlaylist(url)}}.onSuccess{tracks->
            mutableState.value=if(tracks.isEmpty())mutableState.value.copy(isSearching=false,error="Playlist belum memiliki lagu.") else mutableState.value.copy(isSearching=false,searchType="SONGS",results=tracks.map{IOMusSearchResult(it.id,it.url,it.title,it.artist.ifBlank{title},it.thumbnailUrl,"STREAM",it.durationMs)})
        }.onFailure{e->mutableState.value=mutableState.value.copy(isSearching=false,error=e.message?.take(160)?:"Playlist tidak dapat dibuka.")}}
    }
    fun playTrack(track:IOMusTrack){
        val s=mutableState.value;val old=s.queue.indexOfFirst{it.id==track.id};val q=if(old>=0)s.queue else s.queue+track;val index=if(old>=0)old else q.lastIndex
        mutableState.value=s.copy(queue=q,queueIndex=index,currentTrack=track,isResolving=true,error=null);persistQueue(q);persistQueueIndex(index);scope.launch{resolveAndPlay(track,index)}
    }
    fun enqueue(track:IOMusTrack){val s=mutableState.value;if(s.queue.any{it.id==track.id})return;val q=s.queue+track;mutableState.value=s.copy(queue=q);persistQueue(q);if(s.currentTrack==null)playTrack(track)}
    fun playQueueIndex(index:Int){val t=mutableState.value.queue.getOrNull(index)?:return;mutableState.value=mutableState.value.copy(queueIndex=index,currentTrack=t,isResolving=true,error=null);persistQueueIndex(index);scope.launch{resolveAndPlay(t,index)}}
    fun playPlaylist(id:String){val p=mutableState.value.playlists.firstOrNull{it.id==id}?:return;if(p.tracks.isEmpty()){mutableState.value=mutableState.value.copy(error="Playlist belum berisi lagu.");return};mutableState.value=mutableState.value.copy(queue=p.tracks,queueIndex=0);persistQueue(p.tracks);persistQueueIndex(0);playQueueIndex(0)}
    fun togglePlayPause():Boolean{
        val p=player?:return false
        val s=mutableState.value
        val t=s.currentTrack
        if(t==null){val index=s.queueIndex.takeIf{it in s.queue.indices}?:0;if(s.queue.isEmpty())return false;playQueueIndex(index);return true}
        if(p.isPlaying){p.pause();IOMusPlaybackService.stop(appContext)}
        else if(p.currentMediaItem==null||p.playbackState==Player.STATE_ENDED||p.playbackState==Player.STATE_IDLE)playTrack(t)
        else{p.play();IOMusPlaybackService.start(appContext,t)}
        return true
    }
    fun pause(){player?.pause();IOMusPlaybackService.stop(appContext)}
    fun stop(){player?.stop();mutableState.value=mutableState.value.copy(isPlaying=false,currentPositionMs=0L);IOMusPlaybackService.stop(appContext)}
    fun next(){val s=mutableState.value;if(s.queue.isEmpty())return;val n=if(s.shuffleEnabled&&s.queue.size>1)s.queue.indices.filter{it!=s.queueIndex}.random()else s.queueIndex+1;if(n in s.queue.indices)playQueueIndex(n)else if(s.repeatMode==Player.REPEAT_MODE_ALL)playQueueIndex(0)else stop()}
    fun previous(){val p=player?:return;if(p.currentPosition>3000L){p.seekTo(0L);return};val n=mutableState.value.queueIndex-1;if(n>=0)playQueueIndex(n)}
    private suspend fun advanceAfterEnd(){val s=mutableState.value;if(s.repeatMode==Player.REPEAT_MODE_ONE&&s.currentTrack!=null)playTrack(s.currentTrack)else next()}
    fun toggleShuffle(){mutableState.value=mutableState.value.copy(shuffleEnabled=!mutableState.value.shuffleEnabled)}
    fun toggleRepeat(){val n=when(mutableState.value.repeatMode){Player.REPEAT_MODE_OFF->Player.REPEAT_MODE_ALL;Player.REPEAT_MODE_ALL->Player.REPEAT_MODE_ONE;else->Player.REPEAT_MODE_OFF};mutableState.value=mutableState.value.copy(repeatMode=n)}
    fun seekTo(ms:Long){player?.seekTo(ms.coerceAtLeast(0L))}
    fun moveQueueItem(from:Int,to:Int){
        val s=mutableState.value;if(from !in s.queue.indices||to !in s.queue.indices||from==to)return
        val list=s.queue.toMutableList();val moved=list.removeAt(from);list.add(to,moved)
        val currentId=s.currentTrack?.id;val newIndex=list.indexOfFirst{it.id==currentId}
        mutableState.value=s.copy(queue=list,queueIndex=newIndex);persistQueue(list);persistQueueIndex(newIndex)
    }
    fun removeQueueItem(index:Int){
        val s=mutableState.value;if(index !in s.queue.indices)return
        val removedCurrent=index==s.queueIndex
        val list=s.queue.toMutableList().apply{removeAt(index)}
        if(list.isEmpty()){
            stop();mutableState.value=mutableState.value.copy(queue=emptyList(),queueIndex=-1,currentTrack=null,durationMs=0L)
        }else if(removedCurrent){
            mutableState.value=mutableState.value.copy(queue=list,queueIndex=-1,currentTrack=null)
            persistQueueIndex(-1)
            playQueueIndex(index.coerceAtMost(list.lastIndex))
        }else{
            val nextIndex=if(index<s.queueIndex)s.queueIndex-1 else s.queueIndex
            mutableState.value=s.copy(queue=list,queueIndex=nextIndex)
            persistQueueIndex(nextIndex)
        }
        persistQueue(list)
    }
    fun setVolume(v:Float){val n=v.coerceIn(0f,1f);player?.volume=n;prefs.edit().putFloat("volume",n).apply();mutableState.value=mutableState.value.copy(volume=n)}
    fun createPlaylist(name:String):IOMusPlaylist?{val n=name.trim().take(60);if(n.isBlank())return null;val s=mutableState.value;if(s.playlists.any{it.name.equals(n,true)})return null;val p=IOMusPlaylist(UUID.randomUUID().toString(),n,emptyList());val list=s.playlists+p;mutableState.value=s.copy(playlists=list);persistPlaylists(list);return p}
    fun addTrackToPlaylist(track:IOMusTrack,id:String){val s=mutableState.value;val list=s.playlists.map{p->if(p.id==id&&p.tracks.none{it.id==track.id})p.copy(tracks=p.tracks+track)else p};mutableState.value=s.copy(playlists=list);persistPlaylists(list)}
    fun deletePlaylist(id:String){val list=mutableState.value.playlists.filterNot{it.id==id};mutableState.value=mutableState.value.copy(playlists=list);persistPlaylists(list)}
    private suspend fun resolveAndPlay(track:IOMusTrack,index:Int){
        runCatching{withContext(Dispatchers.IO){NewPipeMusicExtractor.resolve(track.url)}}.onSuccess{r->
            val s=mutableState.value;if(s.currentTrack?.id!=track.id||s.queueIndex!=index)return@onSuccess
            val metadata=MediaMetadata.Builder().setTitle(r.title.ifBlank{track.title}).setArtist(r.artist.ifBlank{track.artist}).apply{r.thumbnailUrl.ifBlank{track.thumbnailUrl}.takeIf{it.startsWith("http",true)}?.let{setArtworkUri(Uri.parse(it))}}.build()
            player?.apply{setMediaItem(MediaItem.Builder().setUri(r.streamUrl).setMediaMetadata(metadata).build());prepare();play()}
            val updated=track.copy(title=r.title.ifBlank{track.title},artist=r.artist.ifBlank{track.artist},thumbnailUrl=r.thumbnailUrl.ifBlank{track.thumbnailUrl},durationMs=r.durationMs.takeIf{it>0L}?:track.durationMs)
            mutableState.value=mutableState.value.copy(currentTrack=updated,isResolving=false,error=null,durationMs=updated.durationMs,currentPositionMs=0L);IOMusPlaybackService.start(appContext,updated)
        }.onFailure{e->Log.w(TAG,"Resolve stream gagal",e);mutableState.value=mutableState.value.copy(isResolving=false,isPlaying=false,error=e.message?.take(160)?:"Stream musik tidak dapat dimuat.");IOMusPlaybackService.stop(appContext)}
    }
    private fun readSearchCache(query:String,type:String):List<IOMusSearchResult>?=runCatching{
        val key="search_${type}_${query.lowercase().hashCode()}"
        val savedAt=prefs.getLong("${key}_at",0L)
        if(System.currentTimeMillis()-savedAt>15*60_000L)return@runCatching null
        val array=JSONArray(prefs.getString(key,null)?:return@runCatching null)
        (0 until array.length()).mapNotNull{i->array.optJSONObject(i)?.let{o->IOMusSearchResult(o.optString("id"),o.optString("url"),o.optString("title"),o.optString("subtitle"),o.optString("thumbnail"),o.optString("kind"),o.optLong("duration"))}}
    }.getOrNull()
    private fun persistSearchCache(query:String,type:String,items:List<IOMusSearchResult>){
        val key="search_${type}_${query.lowercase().hashCode()}"
        val data=JSONArray().apply{items.forEach{put(JSONObject().put("id",it.id).put("url",it.url).put("title",it.title).put("subtitle",it.subtitle).put("thumbnail",it.thumbnailUrl).put("kind",it.kind).put("duration",it.durationMs))}}
        prefs.edit().putString(key,data.toString()).putLong("${key}_at",System.currentTimeMillis()).apply()
    }
    private fun persistQueue(q:List<IOMusTrack>){prefs.edit().putString("queue",encodeTracks(q)).apply()}
    private fun persistQueueIndex(index:Int){prefs.edit().putInt("queue_index",index).apply()}
    private fun persistPlaylists(p:List<IOMusPlaylist>){prefs.edit().putString("playlists",encodePlaylists(p)).apply()}
    private fun encodeTracks(q:List<IOMusTrack>)=JSONArray().apply{q.forEach{put(encodeTrack(it))}}.toString()
    private fun decodeTracks(raw:String?):List<IOMusTrack> = runCatching{val a=JSONArray(raw?:"[]");(0 until a.length()).mapNotNull{a.optJSONObject(it)?.let(::decodeTrack)}}.getOrDefault(emptyList())
    private fun encodePlaylists(ps:List<IOMusPlaylist>)=JSONArray().apply{ps.forEach{p->put(JSONObject().put("id",p.id).put("name",p.name).put("tracks",JSONArray().apply{p.tracks.forEach{put(encodeTrack(it))}}))}}.toString()
    private fun decodePlaylists(raw:String?):List<IOMusPlaylist> = runCatching{val a=JSONArray(raw?:"[]");(0 until a.length()).mapNotNull{i->val o=a.optJSONObject(i)?:return@mapNotNull null;IOMusPlaylist(o.optString("id"),o.optString("name"),decodeTracks(o.optJSONArray("tracks")?.toString())).takeIf{it.id.isNotBlank()&&it.name.isNotBlank()}}}.getOrDefault(emptyList())
    private fun encodeTrack(t:IOMusTrack)=JSONObject().put("id",t.id).put("url",t.url).put("title",t.title).put("artist",t.artist).put("thumbnailUrl",t.thumbnailUrl).put("durationMs",t.durationMs)
    private fun decodeTrack(o:JSONObject)=IOMusTrack(o.optString("id"),o.optString("url"),o.optString("title"),o.optString("artist"),o.optString("thumbnailUrl"),o.optLong("durationMs",0L))
}

private data class IOMusResolvedStream(val streamUrl:String,val title:String,val artist:String,val thumbnailUrl:String,val durationMs:Long)
private object NewPipeMusicExtractor{
    private const val UA="Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 Chrome/128.0 Mobile Safari/537.36 NSiO"
    private val client=okhttp3.OkHttpClient.Builder().connectTimeout(20,java.util.concurrent.TimeUnit.SECONDS).readTimeout(35,java.util.concurrent.TimeUnit.SECONDS).retryOnConnectionFailure(true).build()
    @Volatile private var ready=false
    private val streamCache=linkedMapOf<String,Pair<Long,IOMusResolvedStream>>()
    @Synchronized fun invalidate(url:String){streamCache.remove(url)}
    @Synchronized private fun init(){
        if(ready)return
        val downloader=object:org.schabi.newpipe.extractor.downloader.Downloader(){
            override fun execute(request:org.schabi.newpipe.extractor.downloader.Request):org.schabi.newpipe.extractor.downloader.Response{
                val body=request.dataToSend()?.let{okhttp3.RequestBody.create(null,it)}
                val b=okhttp3.Request.Builder().url(request.url()).method(request.httpMethod(),body).header("User-Agent",UA)
                request.headers().forEach{(name,values)->b.removeHeader(name);values.forEach{b.addHeader(name,it)}}
                client.newCall(b.build()).execute().use{r->return org.schabi.newpipe.extractor.downloader.Response(r.code,r.message,r.headers.toMultimap(),r.body?.string().orEmpty(),r.request.url.toString())}
            }
        }
        org.schabi.newpipe.extractor.NewPipe.init(downloader);ready=true
    }
    fun search(query:String,type:String):List<IOMusSearchResult>{
        init();val service=org.schabi.newpipe.extractor.NewPipe.getService("YouTube")
        val filter=when(type){"ARTISTS"->org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory.MUSIC_ARTISTS;"ALBUMS"->org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory.MUSIC_ALBUMS;"PLAYLISTS"->org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory.MUSIC_PLAYLISTS;else->org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory.MUSIC_SONGS}
        val handler=service.searchQHFactory.fromQuery(query,listOf(filter),"");val extractor=service.getSearchExtractor(handler);extractor.fetchPage()
        return extractor.initialPage.items.map{item->
            val stream=item as? org.schabi.newpipe.extractor.stream.StreamInfoItem
            IOMusSearchResult(item.url,item.url,item.name,when(item.infoType.name){"STREAM"->stream?.uploaderName?.takeIf{it.isNotBlank()}?:"Lagu";"CHANNEL"->"Artis";else->if(type=="ALBUMS")"Album" else "Playlist"},item.thumbnails.firstOrNull()?.url.orEmpty(),item.infoType.name,(stream?.duration?:0L)*1000L)
        }
    }
    fun loadPlaylist(url:String):List<IOMusTrack>{
        init();val info=org.schabi.newpipe.extractor.playlist.PlaylistInfo.getInfo(url)
        return info.relatedItems.mapNotNull{item->if(item.url.isBlank())null else IOMusTrack(item.url,item.url,item.name,item.uploaderName,item.thumbnails.firstOrNull()?.url.orEmpty(),item.duration.coerceAtLeast(0L)*1000L)}
    }
    fun resolve(url:String):IOMusResolvedStream{
        init()
        synchronized(this){streamCache[url]?.takeIf{System.currentTimeMillis()-it.first<150_000L}?.let{return it.second}}
        val info=org.schabi.newpipe.extractor.stream.StreamInfo.getInfo(url)
        val stream=info.audioStreams.filter{it.isUrl&&it.content.startsWith("http",true)}.maxByOrNull{it.averageBitrate}?:throw IllegalStateException("YouTube tidak menyediakan audio stream yang dapat diputar.")
        val resolved=IOMusResolvedStream(stream.content,info.name,info.uploaderName,info.thumbnails.firstOrNull()?.url.orEmpty(),info.duration.coerceAtLeast(0L)*1000L)
        synchronized(this){streamCache[url]=System.currentTimeMillis() to resolved;if(streamCache.size>24)streamCache.remove(streamCache.keys.first())}
        return resolved
    }
}
