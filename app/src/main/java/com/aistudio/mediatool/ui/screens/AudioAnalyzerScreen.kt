package com.aistudio.mediatool.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.aistudio.mediatool.core.analysis.*
import com.aistudio.mediatool.ui.components.ToolScaffold
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs

private val profiles = listOf("Nhạc nghe thông thường","Giọng nói / Podcast stereo","Phát sóng")
private val targets = listOf(-14.0,-16.0,-23.0)
private fun number(value: Double?, unit: String = "", decimals: Int = 1): String =
    if (value == null || !value.isFinite()) "—" else String.format(Locale.US,"%.${decimals}f",value) +
        if (unit.isBlank()) "" else " $unit"
private fun time(ms: Long): String {
    val s = ms.coerceAtLeast(0L)/1000
    return if (s >= 3600) String.format(Locale.US,"%d:%02d:%02d",s/3600,(s/60)%60,s%60)
        else String.format(Locale.US,"%d:%02d",s/60,s%60)
}

@Composable
internal fun AudioAnalyzerScreen(
    onNavigateBack: () -> Unit,
    initialSource: Uri? = null,
    initialComparison: Uri? = null,
    vm: AudioAnalysisViewModel = viewModel(),
) {
    LaunchedEffect(initialSource,initialComparison) { vm.seed(initialSource,initialComparison) }
    val state by vm.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var profile by rememberSaveable { mutableIntStateOf(0) }
    var chart by rememberSaveable { mutableIntStateOf(0) }
    var detailed by rememberSaveable { mutableStateOf(false) }
    var listenSecond by rememberSaveable { mutableStateOf(false) }
    var matched by rememberSaveable { mutableStateOf(true) }
    val a = state.first?.report
    val b = state.second?.report
    val chooseA = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.select(it,false); tab=0;listenSecond=false }
    }
    val chooseB = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.select(it,true); listenSecond=false }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null && a != null) vm.export(uri,a,b)
    }
    val active = if (listenSecond && b != null) state.second else state.first
    val gains = AudioComparison.gains(a,b)
    val gain = if (tab != 2 || !matched || gains == null) 1f else if (listenSecond && b != null) gains.second else gains.first

    ToolScaffold(title="Phân tích âm thanh",onNavigateBack=onNavigateBack) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement=Arrangement.spacedBy(12.dp)) {
            if (state.first == null) {
                Text("Kiểm tra bản nhạc hoặc bản ghi âm",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.SemiBold)
                Text("Biết âm thanh có quá lớn, lệch trái/phải hay có điểm cần lưu ý. Không thay đổi tệp gốc.")
                Button(onClick={chooseA.launch(arrayOf("audio/*","video/*","application/ogg"))},
                    enabled=!state.busy,modifier=Modifier.fillMaxWidth()) { Text("Chọn âm thanh hoặc video") }
                Text("Phân tích ngoại tuyến · Mono/stereo · 8–192 kHz",style=MaterialTheme.typography.bodySmall)
            } else {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                        Text(state.first?.name.orEmpty(),fontWeight=FontWeight.SemiBold,maxLines=2)
                        if(a!=null) Text("${a.source.codec.uppercase(Locale.ROOT)} · ${a.source.sampleRate/1000.0} kHz · "+
                            (if(a.source.channels==1)"Mono" else "Stereo")+" · "+time(a.durationMs),
                            style=MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick={chooseA.launch(arrayOf("audio/*","video/*","application/ogg"))},
                                enabled=!state.busy,modifier=Modifier.weight(1f)){Text("Đổi tệp")}
                            Button(onClick={vm.analyze()},enabled=!state.busy,modifier=Modifier.weight(1f)){
                                Text(if(a==null)"Phân tích" else "Đo lại")
                            }
                        }
                    }
                }
            }
            if (state.busy) {
                val progress=state.progress
                val fraction = progress?.fraction
                if (fraction != null) LinearProgressIndicator(progress={fraction},modifier=Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(progress?.message ?: "Đang xử lý...")
                OutlinedButton(onClick=vm::cancel,modifier=Modifier.fillMaxWidth()){Text("Dừng")}
            }
            state.message?.let { Text(it,style=MaterialTheme.typography.bodyMedium) }
            if(a!=null) {
                active?.let { item -> item.report?.let { AnalyzerAudition(item.uri,it,gain,state.busy) } }
                TabRow(selectedTabIndex=tab) {
                    listOf("Tổng quan","Biểu đồ","So sánh").forEachIndexed { i,name ->
                        Tab(selected=tab==i,onClick={tab=i;if(i!=2)listenSecond=false},text={Text(name)})
                    }
                }
                when(tab) {
                    0 -> Overview(a,profile,{profile=it},detailed,{detailed=!detailed})
                    1 -> AnalysisCharts(a,chart,{chart=it})
                    else -> {
                        Text("So sánh trước và sau",style=MaterialTheme.typography.titleMedium)
                        Text("Chọn bản thứ hai để so sánh các số đo và nghe ở cùng vị trí. Ứng dụng không sửa hai tệp.",
                            style=MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick={chooseB.launch(arrayOf("audio/*","video/*","application/ogg"))},
                            enabled=!state.busy,modifier=Modifier.fillMaxWidth()) {
                            Text(state.second?.let {"Đổi bản so sánh"} ?: "Chọn bản so sánh")
                        }
                        state.second?.let { selected ->
                            Text(selected.name,fontWeight=FontWeight.Medium,maxLines=2)
                            if(b==null) Button(onClick={vm.analyze(true)},enabled=!state.busy,
                                modifier=Modifier.fillMaxWidth()){Text("Phân tích bản thứ hai")}
                        }
                        if(b!=null) {
                            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                FilterChip(selected=!listenSecond,onClick={listenSecond=false},label={Text("Nghe bản A")})
                                FilterChip(selected=listenSecond,onClick={listenSecond=true},label={Text("Nghe bản B")})
                            }
                            if(gains!=null) Row(verticalAlignment=Alignment.CenterVertically) {
                                Checkbox(checked=matched,onCheckedChange={matched=it})
                                Text("Cân bằng độ lớn khi nghe")
                            }
                            CompareReports(a,b)
                        }
                    }
                }
                OutlinedButton(onClick={export.launch("phan_tich_am_thanh.json")},enabled=!state.busy,
                    modifier=Modifier.fillMaxWidth()){Text("Lưu báo cáo kỹ thuật (JSON)")}
                Text("Đo bằng libebur128 và PFFFT. Không chấm điểm hay/dở; không xác nhận được nguồn lossless nguyên thủy chỉ từ phổ tần.",
                    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun Overview(report: AudioAnalysisReport, profile: Int, onProfile:(Int)->Unit,
                     detailed:Boolean, onDetails:()->Unit) {
    val target=targets[profile]
    val warnings=report.warnings(-1.0)
    val balance=report.balanceDb
    Text("Kết quả kiểm tra",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
    Text(if(warnings.isEmpty()) "Không phát hiện bất thường theo các tiêu chí đang đo."
        else "${warnings.size} điểm cần lưu ý",color=if(warnings.isEmpty()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
    ChoiceMenu("Mức âm lượng tham chiếu",profiles,profile,onProfile)
    Metric("Âm lượng toàn bài",report.integratedLufs?.let {
        val delta=it-target
        if(abs(delta)<=1.0) "Gần mức tham chiếu" else if(delta>0) "Lớn hơn mức tham chiếu" else "Nhỏ hơn mức tham chiếu"
    } ?: "Chưa xác định","Mức tham chiếu chỉ để so sánh, không phải điểm chất lượng.")
    Metric("Nguy cơ vỡ tiếng",when {
        report.silent -> "Im lặng"
        report.truePeakDbtp==null -> "Chưa xác định"
        report.truePeakDbtp>0 -> "Có đỉnh vượt giới hạn"
        report.truePeakDbtp> -1.0 -> "Hơi sát giới hạn"
        else -> "Có khoảng dự phòng"
    },"Đỉnh vượt giới hạn có thể gây méo khi phát; không khẳng định bản thu đã vỡ tiếng.")
    Metric("Cân bằng trái / phải",when {
        report.source.channels==1 -> "Một kênh (mono)"
        report.silent -> "Không có tín hiệu"
        balance==null -> "Một bên không có tín hiệu"
        abs(balance)<=3.0 -> "Gần cân bằng"
        balance>0 -> "Bên trái lớn hơn"
        else -> "Bên phải lớn hơn"
    })
    Metric("Tín hiệu chạm giới hạn",if(report.fullScaleSamples==0L) "Không phát hiện" else "Có ${report.fullScaleSamples} mẫu",
        "Cần nghe lại vùng được đánh dấu trong biểu đồ nếu có.")
    Metric("Âm lượng thay đổi",number(report.loudnessRangeLu,"LU"),
        "LU là đơn vị chênh lệch độ lớn. Xem biểu đồ để biết đoạn nào lớn hoặc nhỏ hơn.")
    if(warnings.isNotEmpty()) {
        HorizontalDivider()
        warnings.forEach { Text("• $it",style=MaterialTheme.typography.bodyMedium) }
    }
    TextButton(onClick=onDetails,modifier=Modifier.fillMaxWidth()){
        Text(if(detailed)"Ẩn thông số kỹ thuật" else "Xem thông số kỹ thuật")
    }
    if(detailed) {
        Metric("Độ lớn tích hợp",number(report.integratedLufs,"LUFS"),"Mục tiêu: $target LUFS; chênh lệch ${number(report.integratedLufs?.minus(target),"LU")}")
        Metric("Đỉnh thực",number(report.truePeakDbtp,"dBTP"),"Trần tham chiếu −1 dBTP")
        Metric("Cân bằng trái / phải",number(report.balanceDb,"dB"))
        Metric("Đỉnh mẫu số",number(report.samplePeakDbfs,"dBFS"))
        Metric("Mức tín hiệu hiệu dụng",number(report.rmsDbfs,"dBFS"))
        Metric("Chênh đỉnh và mức hiệu dụng",number(report.crestDb,"dB"))
        Metric("Tương quan pha",number(report.correlation,decimals=3))
        Metric("Mẫu vượt toàn thang",report.overScaleSamples.toString())
        Metric("Độ lệch tín hiệu DC",report.dcOffsets.joinToString(" / "){number(it,decimals=6)})
        Metric("Độ sâu bit khai báo",report.source.bits?.let{"$it-bit"} ?: "Không khai báo")
        Metric("Định dạng",report.source.codec.ifBlank{"Không rõ"},
            if(report.source.losslessCodec)"Codec lossless; chưa xác định nguồn gốc trước đó" else "Không xác nhận lossless")
        Metric("Số frame đã đo",report.frames.toString())
        Metric("Số luồng âm thanh",report.source.audioStreams.toString(),"Đã phân tích luồng đầu tiên")
    }
}

@Composable
private fun Metric(label:String,value:String,description:String=""){
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(2.dp)){
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
            Text(label,modifier=Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
            Text(value,modifier=Modifier.weight(1f),fontWeight=FontWeight.SemiBold)
        }
        if(description.isNotBlank()) Text(description,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        HorizontalDivider(Modifier.padding(top=5.dp))
    }
}

@Composable
private fun ChoiceMenu(label:String,options:List<String>,index:Int,onSelect:(Int)->Unit){
    var expanded by remember { mutableStateOf(false) }
    Column(verticalArrangement=Arrangement.spacedBy(3.dp)) {
        Text(label,style=MaterialTheme.typography.bodySmall)
        Box {
            OutlinedButton(onClick={expanded=true},modifier=Modifier.fillMaxWidth()){
                Text(options[index.coerceIn(options.indices)])
            }
            DropdownMenu(expanded=expanded,onDismissRequest={expanded=false}){
                options.forEachIndexed { i,name ->
                    DropdownMenuItem(text={Text(name)},onClick={onSelect(i);expanded=false})
                }
            }
        }
    }
}

@Composable
private fun AnalysisCharts(report: AudioAnalysisReport,chart:Int,onChart:(Int)->Unit){
    ChoiceMenu("Xem biểu đồ",listOf("Âm trầm, trung, cao","Bản đồ tần số","Âm lượng theo thời gian","Trái / phải"),chart,onChart)
    when(chart){
        0->{
            SpectrumChart(report)
            report.frequencyShares()?.let { shares ->
                listOf("Âm trầm","Âm trung","Âm cao").forEachIndexed { i,label ->
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        Text(label,modifier=Modifier.weight(1f))
                        LinearProgressIndicator(progress={shares[i].toFloat().coerceIn(0f,1f)},modifier=Modifier.weight(2f))
                        Text(number(shares[i]*100,"%",0))
                    }
                }
            } ?: Text("Không đủ năng lượng phổ để tính tỷ lệ.")
            Text("Các dải chỉ mô tả năng lượng của âm thanh, không có tỷ lệ lý tưởng cho mọi bản nhạc.",
                style=MaterialTheme.typography.bodySmall)
        }
        1->{
            SpectrogramChart(report)
            Text("Màu sáng hơn thể hiện năng lượng lớn hơn. Biểu đồ dùng dải 20 Hz đến ${report.frequencyLimitHz} Hz, thang log; tổng hợp các cửa sổ FFT.",
                style=MaterialTheme.typography.bodySmall)
        }
        2->{
            VolumeChart(report)
            Text("Mức tín hiệu (RMS) theo thời gian. Vùng có mẫu chạm toàn thang được đánh dấu; vùng rộng có thể chứa một đỉnh rất ngắn.",
                style=MaterialTheme.typography.bodySmall)
            report.timeline.filter { it.fullScale>0 }.take(8).forEach { point ->
                Text("Vùng ${time(point.startFrame*1000/report.source.sampleRate)} – "+
                    "${time((point.startFrame+point.frames)*1000/report.source.sampleRate)}: ${point.fullScale} mẫu chạm toàn thang",
                    style=MaterialTheme.typography.bodySmall)
            }
        }
        else->{
            if(report.source.channels==1) Text("Đây là nguồn mono, không có hai kênh để so sánh.")
            else{
                report.channelRmsDbfs.forEachIndexed { i,db ->
                    Text(if(i==0)"Bên trái" else "Bên phải")
                    LinearProgressIndicator(progress={(((db ?: -80.0)+80)/80).toFloat().coerceIn(0f,1f)},
                        modifier=Modifier.fillMaxWidth())
                    Text(number(db,"dBFS"),style=MaterialTheme.typography.bodySmall)
                }
                Metric("Độ tương thích hai kênh",number(report.correlation,decimals=2),
                    "−1: ngược pha · +1: cùng pha. Số âm kéo dài có thể gây mất tín hiệu khi nghe mono.")
                report.timeline.filter{(it.minCorrelation ?: 0.0)<-0.3}.take(8).forEach{point ->
                    Text("Có khối tín hiệu tương quan âm trong vùng ${time(point.startFrame*1000/report.source.sampleRate)} – "+
                        time((point.startFrame+point.frames)*1000/report.source.sampleRate),style=MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
    if(chart==1 || chart==2) Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
        Text("0:00",style=MaterialTheme.typography.bodySmall)
        Text(time(report.durationMs),style=MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun SpectrumChart(report:AudioAnalysisReport){
    val line=MaterialTheme.colorScheme.primary
    val grid=MaterialTheme.colorScheme.outlineVariant
    Canvas(Modifier.fillMaxWidth().height(164.dp).semantics{contentDescription="Phổ tần trung bình từ thấp đến cao"}){
        for(i in 0..4)drawLine(grid,Offset(0f,size.height*i/4),Offset(size.width,size.height*i/4))
        val width=size.width/report.spectrum.size
        report.spectrum.forEachIndexed { i,power ->
            val ratio=(((powerDb(power) ?: -100.0)+100)/100).toFloat().coerceIn(0f,1f)
            val h=ratio*size.height
            drawRect(line,Offset(i*width,size.height-h),Size((width-1f).coerceAtLeast(0.5f),h))
        }
    }
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
        Text("20 Hz");Text("Tần số (log)");Text("${report.frequencyLimitHz/1000.0} kHz")
    }
}

@Composable
private fun SpectrogramChart(report:AudioAnalysisReport){
    val low=Color(0xFF101A30);val mid=Color(0xFF176D9A);val high=Color(0xFFFFDD69)
    Canvas(Modifier.fillMaxWidth().height(180.dp).semantics{contentDescription="Bản đồ tần số theo thời gian"}){
        val h=size.height/64
        report.timeline.forEach { p ->
            val x=p.startFrame.toDouble()/report.frames*size.width
            val w=p.frames.toDouble()/report.frames*size.width
            p.bands.forEachIndexed { i,power ->
                val ratio=(((powerDb(power)?:-100.0)+100)/100).toFloat().coerceIn(0f,1f)
                val color=if(ratio<0.5f)lerp(low,mid,ratio*2)else lerp(mid,high,ratio*2-1)
                drawRect(color,Offset(x.toFloat(),size.height-(i+1)*h),Size(w.toFloat()+0.5f,h+0.5f))
            }
        }
    }
}
@Composable
private fun VolumeChart(report:AudioAnalysisReport){
    val line=MaterialTheme.colorScheme.primary
    val error=MaterialTheme.colorScheme.error
    val grid=MaterialTheme.colorScheme.outlineVariant
    Canvas(Modifier.fillMaxWidth().height(156.dp).semantics{contentDescription="Mức tín hiệu theo thời gian"}){
        for(i in 0..4)drawLine(grid,Offset(0f,size.height*i/4),Offset(size.width,size.height*i/4))
        val path=Path()
        report.timeline.forEachIndexed { i,p ->
            val x=(p.startFrame+p.frames/2.0)/report.frames*size.width
            val y=(1-(((powerDb(p.rmsPower)?:-80.0)+80)/80).coerceIn(0.0,1.0))*size.height
            if(i==0)path.moveTo(x.toFloat(),y.toFloat()) else path.lineTo(x.toFloat(),y.toFloat())
            if(p.fullScale>0)drawRect(error.copy(alpha=0.15f),Offset((p.startFrame.toDouble()/report.frames*size.width).toFloat(),0f),
                Size((p.frames.toDouble()/report.frames*size.width).toFloat(),size.height))
        }
        drawPath(path,line,style=Stroke(2.dp.toPx()))
    }
}
@Composable
private fun Waveform(report:AudioAnalysisReport,position:Long){
    val line=MaterialTheme.colorScheme.primary
    val marker=MaterialTheme.colorScheme.onSurface
    Canvas(Modifier.fillMaxWidth().height(65.dp).semantics{contentDescription="Dạng sóng và vị trí phát"}){
        val half=size.height/2
        report.timeline.forEach { p ->
            val x=((p.startFrame+p.frames/2.0)/report.frames*size.width).toFloat()
            val top=(half-half*p.maximum.coerceIn(-1.0,1.0)).toFloat()
            val bottom=(half-half*p.minimum.coerceIn(-1.0,1.0)).toFloat()
            drawLine(line,Offset(x,top),Offset(x,bottom),strokeWidth=(size.width/report.timeline.size).coerceIn(1f,4f))
        }
        val x=(position.toDouble()/report.durationMs.coerceAtLeast(1)).coerceIn(0.0,1.0).toFloat()*size.width
        drawLine(marker,Offset(x,0f),Offset(x,size.height),strokeWidth=2.dp.toPx())
    }
}

@Composable
private fun AnalyzerAudition(uri:Uri,report:AudioAnalysisReport,gain:Float,busy:Boolean){
    if(report.source.audioStreams>1){
        Text("Nghe thử chưa hỗ trợ chọn luồng đối với tệp nhiều luồng. Kết quả đo thuộc luồng đầu tiên.",
            style=MaterialTheme.typography.bodySmall)
        return
    }
    val context=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current
    val player=remember{
        ExoPlayer.Builder(context).build().apply{
            setAudioAttributes(AudioAttributes.DEFAULT,true)
            trackSelectionParameters=trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO,true).build()
        }
    }
    var loaded by remember{mutableStateOf<Uri?>(null)}
    var position by remember{mutableLongStateOf(0L)}
    var playing by remember{mutableStateOf(false)}
    var playbackError by remember{mutableStateOf(false)}
    DisposableEffect(player,lifecycle){
        val observer=LifecycleEventObserver{_,event->if(event==Lifecycle.Event.ON_STOP)player.pause()}
        lifecycle.lifecycle.addObserver(observer)
        onDispose{lifecycle.lifecycle.removeObserver(observer);player.release()}
    }
    LaunchedEffect(uri){
        val resume=loaded!=null && player.playWhenReady && !busy
        val start=if(loaded==null)0L else player.currentPosition.coerceIn(0L,report.durationMs)
        playbackError=false
        player.volume=gain
        player.setMediaItem(MediaItem.fromUri(uri),start)
        player.prepare();player.playWhenReady=resume;loaded=uri
    }
    LaunchedEffect(gain){player.volume=gain.coerceIn(0f,1f)}
    LaunchedEffect(busy){if(busy)player.pause()}
    LaunchedEffect(player){
        while(true){
            position=player.currentPosition.coerceAtLeast(0L)
            playing=player.isPlaying
            playbackError=player.playerError!=null
            delay(150)
        }
    }
    Waveform(report,position)
    Slider(value=(position.toDouble()/report.durationMs.coerceAtLeast(1)).toFloat().coerceIn(0f,1f),
        onValueChange={player.seekTo((it*report.durationMs).toLong());position=(it*report.durationMs).toLong()},
        enabled=!busy&&!playbackError)
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween){
        Text("${time(position)} / ${time(report.durationMs)}",style=MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick={
            if(player.playWhenReady&&player.playbackState!=Player.STATE_ENDED)player.pause()
            else{if(player.playbackState==Player.STATE_ENDED)player.seekTo(0);player.play()}
        },enabled=!busy&&!playbackError){Text(if(playing)"Tạm dừng" else "Nghe thử")}
    }
    if(playbackError)Text("Định dạng này đo được nhưng trình phát thiết bị không mở được.",style=MaterialTheme.typography.bodySmall)
}

@Composable
private fun CompareReports(a:AudioAnalysisReport,b:AudioAnalysisReport){
    Text("A: ${a.source.name}",maxLines=2)
    Text("B: ${b.source.name}",maxLines=2)
    Row(Modifier.fillMaxWidth()){Text("Chỉ số",Modifier.weight(1.4f));Text("A",Modifier.weight(1f));Text("B",Modifier.weight(1f))}
    HorizontalDivider()
    val rows=listOf(
        Triple("Độ lớn",number(a.integratedLufs,"LUFS"),number(b.integratedLufs,"LUFS")),
        Triple("Đỉnh thực",number(a.truePeakDbtp,"dBTP"),number(b.truePeakDbtp,"dBTP")),
        Triple("Độ biến thiên",number(a.loudnessRangeLu,"LU"),number(b.loudnessRangeLu,"LU")),
        Triple("Chạm toàn thang",a.fullScaleSamples.toString(),b.fullScaleSamples.toString()),
        Triple("Thời lượng",time(a.durationMs),time(b.durationMs))
    )
    rows.forEach { row ->
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(4.dp)){
            Text(row.first,Modifier.weight(1.4f),style=MaterialTheme.typography.bodySmall)
            Text(row.second,Modifier.weight(1f),style=MaterialTheme.typography.bodySmall)
            Text(row.third,Modifier.weight(1f),style=MaterialTheme.typography.bodySmall)
        };HorizontalDivider()
    }
    if(abs(a.durationMs-b.durationMs)>100L) Text("Hai tệp khác thời lượng; nghe cùng vị trí thời gian không có nghĩa đã căn chỉnh từng mẫu.",style=MaterialTheme.typography.bodySmall)
    Text("Các thay đổi không tự động đồng nghĩa chất lượng tốt hơn. Hãy nghe cả hai bản.",style=MaterialTheme.typography.bodySmall)
}
