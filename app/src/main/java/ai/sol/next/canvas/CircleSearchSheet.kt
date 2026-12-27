package ai.sol.next.canvas

import ai.sol.next.canvas.orbit.OrbitIcon
import ai.sol.next.canvas.orbit.OrbitIconKind
import ai.sol.next.canvas.orbit.OrbitWorkspaceTheme
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.vision.CircleLocator
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The same integer destination rectangle drives both rendering and inverse hit testing.
 * All retained geometry is half-open in the unscaled source bitmap, never in window pixels. */
internal data class CircleFit(
    val sourceW:Int, val sourceH:Int, val left:Int, val top:Int, val width:Int, val height:Int,
) {
    companion object {
        fun fit(sourceW:Int,sourceH:Int,viewW:Int,viewH:Int):CircleFit? {
            if(minOf(sourceW,sourceH,viewW,viewH)<=0)return null
            val scale=min(viewW.toDouble()/sourceW,viewH.toDouble()/sourceH)
            val w=(sourceW*scale).roundToInt().coerceIn(1,viewW)
            val h=(sourceH*scale).roundToInt().coerceIn(1,viewH)
            return CircleFit(sourceW,sourceH,(viewW-w)/2,(viewH-h)/2,w,h)
        }
    }
    fun inside(x:Float,y:Float)=x>=left && x<left+width && y>=top && y<top+height
    fun x(pixel:Int)=left+pixel.toDouble().times(width).div(sourceW).toFloat()
    fun y(pixel:Int)=top+pixel.toDouble().times(height).div(sourceH).toFloat()
    fun selection(a:Float,b:Float,c:Float,d:Float):PixelSelection? =
        PixelSelection.resolve(sourceW,sourceH,width,height,a-left,b-top,c-left,d-top)

    /** When boxes overlap the small, precise target wins. Every candidate also has its own chip. */
    fun hit(x:Float,y:Float,areas:List<CircleRegion>):CircleRegion? {
        if(!inside(x,y))return null
        return areas.filter { item->
            val box=item.rect
            x>=this.x(box.left) && x<this.x(box.right) && y>=this.y(box.top) && y<this.y(box.bottom)
        }.minByOrNull { (it.rect.right-it.rect.left).toLong()*(it.rect.bottom-it.rect.top) }
    }
}

internal data class CircleRegion(val rect:PixelSelection,val evidence:String="",val suggested:Boolean=false,val hand:Boolean=false) {
    val largeEnough get()=rect.right-rect.left>=8 && rect.bottom-rect.top>=8
}

/** A gesture, undo or explicit clear always wins against late recognition. */
internal data class CircleSelectionState(
    val pass:Long=0,
    val locating:Boolean=true,
    val choices:List<CircleRegion> = emptyList(),
    val history:List<CircleRegion> = emptyList(),
    val interacted:Boolean=false,
    val failed:Boolean=false,
) {
    val selected get()=history.lastOrNull()
    fun touched()=copy(interacted=true)
    fun choose(region:CircleRegion)=copy(interacted=true,
        history=if(selected==region)history else (history+region).takeLast(24))
    fun undo()=copy(history=history.dropLast(1),interacted=true)
    fun clear()=copy(history=emptyList(),interacted=true)
    fun rerun()=CircleSelectionState(pass=pass+1,history=history.takeIf { selected?.hand==true }.orEmpty())
    fun arrived(request:Long,items:List<CircleRegion>,failure:Boolean=false):CircleSelectionState {
        if(pass!=request || !locating)return this
        val only=items.singleOrNull { it.suggested }
        val automatic=if(!interacted && history.isEmpty() && !failure && only!=null)listOf(only) else history
        return copy(locating=false,choices=items,history=automatic,failed=failure)
    }
}

private class CircleWords(val lang:String) {
    operator fun invoke(zh:String,en:String,ru:String)=when(lang){"zh"->zh;"ru"->ru;else->en}
    val title get()=invoke("即圈即搜","Circle to search","Поиск по области")
    val cancel get()=invoke("取消","Cancel","Отмена")
    val find get()=invoke("重新定位","Locate again","Найти снова")
    val prompt get()=invoke("识别选区里的内容，搜索相关资料","Identify what is selected and find relevant information",
        "Определи, что выделено, и найди информацию об этом")
    val privacy get()=invoke("选区由本机识别，必要时仅把选区发给当前模型，文字线索用于联网搜索。",
        "Recognition runs on this device. If needed, only the selected area goes to your model. Text clues are used for web search.",
        "Распознавание на устройстве. При необходимости модели отправляется только выделенная область. Текст используется для поиска в интернете.")
}

@Composable internal fun CircleSearchSheet(
    bitmap:Bitmap,initialQuery:String,onDismiss:()->Unit,forTask:Boolean=false,onSearch:(Rect,String,String)->Unit,
) {
    key(bitmap) {
        val context=LocalContext.current.applicationContext
        val language=LocalSolLanguage.current.code.substringBefore('-')
        val t=remember(language){CircleWords(language)}
        val palette=rememberOrbitPalette(MaterialTheme.colorScheme.surface.luminance()<.43f)
        var query by remember {mutableStateOf(initialQuery.trim().ifEmpty {t.prompt})}
        var target by remember {mutableStateOf(query)}
        var state by remember {mutableStateOf(CircleSelectionState())}
        var freehand by remember {mutableStateOf(true)}
        var touching by remember {mutableStateOf(false)}
        var finished by remember {mutableStateOf(false)}
        var invalidStroke by remember {mutableStateOf(false)}
        val currentDismiss by rememberUpdatedState(onDismiss)
        val currentSearch by rememberUpdatedState(onSearch)
        val valid=!bitmap.isRecycled && bitmap.width>=8 && bitmap.height>=8
        val selected=state.selected
        val dirty=query.trim()!=target
        val selectable=valid && !finished && !touching && query.isNotBlank()

        fun dismiss() {
            if(!finished){finished=true;currentDismiss()}
        }
        fun relocate() {
            if(!selectable)return
            target=query.trim()
            invalidStroke=false
            state=state.rerun()
        }
        fun choose(item:CircleRegion) {
            if(finished)return
            if(!item.largeEnough){invalidStroke=true;return}
            invalidStroke=false
            state=state.choose(item)
        }
        fun submit() {
            val chosen=state.selected ?: return
            if(finished || touching || invalidStroke || bitmap.isRecycled || query.isBlank() || !chosen.largeEnough)return
            val r=chosen.rect
            if(r.left<0 || r.top<0 || r.right>bitmap.width || r.bottom>bitmap.height ||
                r.left>=r.right || r.top>=r.bottom)return
            finished=true
            val clue=chosen.evidence.takeIf {!chosen.hand && query.trim()==target && chosen in state.choices}.orEmpty()
            currentSearch(Rect(r.left,r.top,r.right,r.bottom),query.trim(),clue)
        }
        LaunchedEffect(state.pass,finished) {
            if(finished || !valid)return@LaunchedEffect
            val pass=state.pass
            val goal=target
            try {
                val items=withContext(Dispatchers.Default) {
                    val found=CircleLocator.locate(context,bitmap,goal)
                    val single=found.count {it.suggested}==1
                    found.mapNotNull { candidate->
                        val r=candidate.bounds
                        // Reject rather than silently widen, repair or shift an invalid crop.
                        if(r.left<0 || r.top<0 || r.right>bitmap.width || r.bottom>bitmap.height ||
                            r.left>=r.right || r.top>=r.bottom)null
                        else CircleRegion(PixelSelection(r.left,r.top,r.right,r.bottom),
                            candidate.evidence,single && candidate.suggested).takeIf {it.largeEnough}
                    }
                }
                ensureActive()
                if(!finished) {
                    val now=if(query.trim()==goal)state else state.touched()
                    state=now.arrived(pass,items)
                }
            } catch(c:CancellationException){throw c}
            catch(_:Exception){if(!finished)state=state.arrived(pass,emptyList(),true)}
        }

        Dialog(onDismissRequest=::dismiss,properties=DialogProperties(
            usePlatformDefaultWidth=false,decorFitsSystemWindows=false,dismissOnClickOutside=false,
            securePolicy=if(forTask)androidx.compose.ui.window.SecureFlagPolicy.SecureOn else androidx.compose.ui.window.SecureFlagPolicy.Inherit)) {
            OrbitWorkspaceTheme(palette) {
                val focus=LocalFocusManager.current
                val colors=MaterialTheme.colorScheme
                Surface(Modifier.fillMaxSize().testTag("circle-search"),color=palette.bg) {
                    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                        val sideBySide=maxWidth>=600.dp && (maxWidth>maxHeight || maxWidth>=840.dp)
                        val short=maxHeight<490.dp
                        val pad=if(maxWidth>=600.dp)20.dp else 12.dp
                        val gap=if(short)5.dp else 9.dp
                        val sideWidth=(maxWidth*.43f).coerceIn(286.dp,440.dp)
                        val controlsHeight=(maxHeight*.56f).coerceAtLeast(64.dp)
                        val tip=when {
                            !valid->t("图片不可用，请重新选择","Image unavailable. Choose another.","Изображение недоступно. Выберите другое.")
                            invalidStroke->t("请重新圈选至少 8 × 8 像素的区域","Select an area of at least 8 × 8 pixels","Выделите область не менее 8 × 8 пикселей")
                            dirty->t("指令已改，可重新定位或沿用选区","Locate again or keep this selection","Найдите заново или оставьте область")
                            selected!=null->{
                                val box=selected.rect
                                val caption=when {
                                    selected.hand->t("手动选区","Manual","Вручную")
                                    selected.suggested->t("建议选区","Suggested","Предложено")
                                    else->t("已选区域","Selected","Выделено")
                                }
                                "$caption   ·   ${box.right-box.left} × ${box.bottom-box.top} px"
                            }
                            state.locating->t("正在本机定位，也可直接圈选","Finding on device. Draw any time.","Поиск на устройстве. Можно обвести вручную.")
                            state.choices.isNotEmpty()->t("点选目标，或在图上重新圈画","Choose a target or draw on the image","Выберите объект или обведите его")
                            state.failed->t("本机定位未完成，可手动画框","Could not locate. Draw a selection.","Не удалось найти. Выделите вручную.")
                            else->t("请手动圈选，松手后按外接矩形搜索","Draw a shape to select its bounding box","Обведите объект для выбора прямоугольной области")
                        }

                        @Composable fun header() {
                            Row(Modifier.fillMaxWidth().heightIn(min=44.dp),verticalAlignment=Alignment.CenterVertically,
                                horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                OrbitIcon(OrbitIconKind.SEARCH,palette.blue,21.dp)
                                Text(if(forTask) "圈选目标" else t.title,Modifier.weight(1f),fontFamily=FontFamily.Serif,
                                    fontSize=if(short)18.sp else 22.sp,fontWeight=FontWeight.SemiBold,
                                    color=palette.ink,maxLines=2,overflow=TextOverflow.Ellipsis)
                                TextButton(onClick=::dismiss,enabled=!finished,modifier=Modifier.testTag("circle-cancel")){Text(t.cancel)}
                            }
                        }
                        @Composable fun stage(modifier:Modifier) {
                            Column(modifier,verticalArrangement=Arrangement.spacedBy(gap)) {
                                if(valid)CircleArtwork(
                                    bitmap=bitmap,model=state,freehand=freehand,enabled=!finished,
                                    description=t("点选候选区域，或拖动圈选。手画圈会转为外接矩形。",
                                        "Tap a candidate or drag. A freehand outline becomes a bounding box.",
                                        "Выберите область или обведите её. Контур станет прямоугольником."),
                                    onTouch={down->
                                        touching=down
                                        if(down){state=state.touched();invalidStroke=false}
                                    },onChoose=::choose,onInvalid={invalidStroke=true},
                                    modifier=Modifier.fillMaxWidth().weight(1f))
                                else Spacer(Modifier.weight(1f))
                                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
                                    horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                                    if(state.locating && valid)CircularProgressIndicator(Modifier.size(15.dp),strokeWidth=2.dp)
                                    Text(tip,Modifier.weight(1f).testTag("circle-status"),style=MaterialTheme.typography.bodySmall,
                                        color=if(selected==null)colors.onSurfaceVariant else colors.primary,
                                        maxLines=if(short)1 else 2,overflow=TextOverflow.Ellipsis)
                                }
                            }
                        }
                        @Composable fun controls(modifier:Modifier) {
                            Column(modifier,verticalArrangement=Arrangement.spacedBy(gap)) {
                                CircleTools(t,freehand,!touching && !finished,state.history.isNotEmpty(),
                                    onMode={freehand=it;invalidStroke=false},
                                    undo={state=state.undo();invalidStroke=false},
                                    clear={state=state.clear();invalidStroke=false})
                                if(state.choices.isNotEmpty()) {
                                    LazyRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                                        itemsIndexed(state.choices) {i,item->
                                            val label=item.evidence.replace('\n',' ').trim().ifEmpty {
                                                t("候选","Candidate","Область")
                                            }
                                            FilterChip(selected=selected==item,enabled=!finished && !touching,
                                                onClick={focus.clearFocus();choose(item)},
                                                label={Text("${i+1}  ·  $label",maxLines=1,overflow=TextOverflow.Ellipsis)},
                                                modifier=Modifier.widthIn(max=184.dp).testTag("circle-candidate-$i"))
                                        }
                                    }
                                }
                                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
                                    horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                                    OutlinedTextField(query,{query=it},enabled=!finished,
                                        label={Text(if(forTask) "目标与要求" else t("搜索指令","Search instruction","Что искать"),maxLines=1)},
                                        minLines=1,maxLines=if(short)1 else 2,
                                        keyboardOptions=KeyboardOptions(imeAction=ImeAction.Done),
                                        keyboardActions=KeyboardActions(onDone={focus.clearFocus()}),
                                        modifier=Modifier.weight(1f).testTag("circle-query"))
                                    TextButton(onClick={focus.clearFocus();relocate()},enabled=selectable && (!state.locating || dirty),
                                        modifier=Modifier.widthIn(max=108.dp).testTag("circle-locate")) {Text(t.find)}
                                }
                                Text(if(forTask) "仅截取所选区域。下一步可以补充语音并确认用途。" else t.privacy,style=MaterialTheme.typography.bodySmall,color=palette.ink2)
                                Button(onClick={focus.clearFocus();submit()},enabled=selectable && selected?.largeEnough==true && !invalidStroke,
                                    modifier=Modifier.fillMaxWidth().heightIn(min=48.dp).testTag("circle-submit")) {
                                    OrbitIcon(OrbitIconKind.SEARCH,palette.onBlue,18.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text(if(forTask) "使用选区" else t("搜索选区","Search selection","Искать в области"))
                                }
                            }
                        }

                        Column(Modifier.fillMaxSize().padding(horizontal=pad).padding(bottom=gap),
                            verticalArrangement=Arrangement.spacedBy(gap)) {
                            header()
                            if(sideBySide) {
                                Row(Modifier.fillMaxWidth().weight(1f),horizontalArrangement=Arrangement.spacedBy(16.dp)) {
                                    stage(Modifier.weight(1f).fillMaxHeight())
                                    controls(Modifier.width(sideWidth)
                                        .fillMaxHeight().verticalScroll(rememberScrollState()))
                                }
                            } else {
                                stage(Modifier.fillMaxWidth().weight(1f))
                                controls(Modifier.fillMaxWidth().heightIn(max=controlsHeight)
                                    .verticalScroll(rememberScrollState()))
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun CircleTools(
    t:CircleWords,freehand:Boolean,enabled:Boolean,hasSelection:Boolean,
    onMode:(Boolean)->Unit,undo:()->Unit,clear:()->Unit,
) {
    val c=MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement=Arrangement.spacedBy(5.dp),verticalAlignment=Alignment.CenterVertically) {
        for(draw in listOf(true,false)) {
            val chosen=draw==freehand
            val ink=if(chosen)c.onPrimary else c.onSurfaceVariant
            Surface(selected=chosen,enabled=enabled,onClick={onMode(draw)},
                color=if(chosen)c.primary else c.surfaceVariant,shape=RoundedCornerShape(14.dp),
                modifier=Modifier.testTag(if(draw)"circle-freehand" else "circle-rectangle")) {
                Row(Modifier.padding(horizontal=11.dp,vertical=9.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    Canvas(Modifier.size(16.dp)) {
                        val edge=Stroke(width=1.55.dp.toPx(),cap=StrokeCap.Round)
                        if(draw)drawOval(ink,Offset(1.dp.toPx(),2.dp.toPx()),
                            Size(size.width-2.dp.toPx(),size.height-4.dp.toPx()),style=edge)
                        else drawRect(ink,Offset(1.dp.toPx(),2.dp.toPx()),
                            Size(size.width-2.dp.toPx(),size.height-4.dp.toPx()),style=edge)
                    }
                    Text(if(draw)t("圈选","Circle","Контур") else t("框选","Box","Рамка"),
                        color=ink,style=MaterialTheme.typography.labelLarge)
                }
            }
        }
        val undoText=t("撤销","Undo","Отменить выделение")
        IconButton(onClick=undo,enabled=enabled && hasSelection,modifier=Modifier.testTag("circle-undo")
            .semantics {contentDescription=undoText}) {
            OrbitIcon(OrbitIconKind.HISTORY,LocalContentColor.current,19.dp)
        }
        val clearText=t("清空选区","Clear selection","Очистить выделение")
        IconButton(onClick=clear,enabled=enabled && hasSelection,modifier=Modifier.testTag("circle-clear")
            .semantics {contentDescription=clearText}) {
            OrbitIcon(OrbitIconKind.TRASH,LocalContentColor.current,19.dp)
        }
    }
}

/** The bounding extent is independent of path decimation. The final crop uses every sampled point. */
internal class CircleTrace(
    private val fit:CircleFit,private val freehand:Boolean,private val x0:Float,private val y0:Float,
) {
    private var xMin=x0
    private var yMin=y0
    private var xMax=x0
    private var yMax=y0
    private var distance=0f
    fun move(x:Float,y:Float) {
        if(!x.isFinite() || !y.isFinite())return
        val px=x.coerceIn(fit.left.toFloat(),(fit.left+fit.width).toFloat())
        val py=y.coerceIn(fit.top.toFloat(),(fit.top+fit.height).toFloat())
        distance=maxOf(distance,abs(px-x0),abs(py-y0))
        xMin=min(if(freehand)xMin else x0,px)
        yMin=min(if(freehand)yMin else y0,py)
        xMax=max(if(freehand)xMax else x0,px)
        yMax=max(if(freehand)yMax else y0,py)
    }
    fun dragged(threshold:Float)=distance>=threshold
    fun selection(minimum:Float):PixelSelection? {
        if(!fit.inside(x0,y0) || xMax-xMin<minimum || yMax-yMin<minimum)return null
        return fit.selection(xMin,yMin,xMax,yMax)
    }
}

@Composable private fun CircleArtwork(
    bitmap:Bitmap,model:CircleSelectionState,freehand:Boolean,enabled:Boolean,description:String,
    onTouch:(Boolean)->Unit,onChoose:(CircleRegion)->Unit,onInvalid:()->Unit,modifier:Modifier,
) {
    val image=remember(bitmap){bitmap.asImageBitmap()}
    val latest by rememberUpdatedState(model)
    val touch by rememberUpdatedState(onTouch)
    val choose by rememberUpdatedState(onChoose)
    val invalid by rememberUpdatedState(onInvalid)
    var drawing by remember {mutableStateOf(false)}
    var drawnBox by remember {mutableStateOf<PixelSelection?>(null)}
    val trail=remember {mutableStateListOf<Offset>()}
    val path=remember {Path()}
    val dotInk=remember {android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        textAlign=android.graphics.Paint.Align.CENTER
        typeface=android.graphics.Typeface.DEFAULT_BOLD
        color=android.graphics.Color.WHITE
    }}
    var layoutSize by remember {mutableStateOf(IntSize.Zero)}
    val fit=remember(layoutSize,bitmap) {
        CircleFit.fit(bitmap.width,bitmap.height,layoutSize.width,layoutSize.height)
    }
    Canvas(modifier.clip(RoundedCornerShape(20.dp)).background(Color(0xFF101B31))
        .testTag("circle-image").semantics {contentDescription=description}
        .onSizeChanged {layoutSize=it}
        .pointerInput(bitmap,fit,freehand,enabled) {
            val f=fit ?: return@pointerInput
            if(!enabled)return@pointerInput
            val threshold=4.dp.toPx()
            val minimum=2.dp.toPx()
            awaitEachGesture {
                val down=awaitFirstDown(requireUnconsumed=true)
                val origin=down.position
                if(!f.inside(origin.x,origin.y))return@awaitEachGesture
                down.consume()
                val trace=CircleTrace(f,freehand,origin.x,origin.y)
                touch(true)
                trail.clear();trail.add(origin)
                try {
                    while(true) {
                        val event=awaitPointerEvent()
                        val change=event.changes.singleOrNull {it.id==down.id} ?: break
                        if(change.isConsumed || event.changes.any {it.id!=down.id && it.pressed})break
                        val p=change.position
                        change.consume()
                        if(!p.x.isFinite() || !p.y.isFinite())break
                        trace.move(p.x,p.y)
                        if(trace.dragged(threshold)) {
                            drawing=true
                            drawnBox=trace.selection(0f)
                            if(freehand) {
                                val clamped=Offset(p.x.coerceIn(f.left.toFloat(),(f.left+f.width).toFloat()),
                                    p.y.coerceIn(f.top.toFloat(),(f.top+f.height).toFloat()))
                                if(trail.size>=1024) {
                                    val reduced=trail.filterIndexed {i,_->i%2==0}
                                    trail.clear();trail.addAll(reduced)
                                }
                                trail.add(clamped)
                            }
                        }
                        if(!change.pressed) {
                            if(trace.dragged(threshold)) {
                                val rect=trace.selection(minimum)
                                if(rect==null)invalid() else choose(CircleRegion(rect,hand=true))
                            } else f.hit(origin.x,origin.y,latest.choices)?.let(choose)
                            break
                        }
                    }
                } finally {
                    drawing=false;drawnBox=null;trail.clear();touch(false)
                }
            }
        }) {
        if(bitmap.isRecycled)return@Canvas
        val f=fit ?: return@Canvas
        drawImage(image,srcOffset=IntOffset.Zero,srcSize=IntSize(bitmap.width,bitmap.height),
            dstOffset=IntOffset(f.left,f.top),dstSize=IntSize(f.width,f.height),filterQuality=FilterQuality.Low)
        val left=f.left.toFloat();val top=f.top.toFloat()
        val right=left+f.width;val bottom=top+f.height
        val blue=Color(0xFF2766DE)
        val selected=if(drawing)drawnBox else model.selected?.rect
        clipRect(left,top,right,bottom) {
            if(selected!=null) {
                val x=f.x(selected.left);val y=f.y(selected.top)
                val x2=f.x(selected.right);val y2=f.y(selected.bottom)
                val shade=Color(0x91040E22)
                drawRect(shade,Offset(left,top),Size(f.width.toFloat(),y-top))
                drawRect(shade,Offset(left,y2),Size(f.width.toFloat(),bottom-y2))
                drawRect(shade,Offset(left,y),Size(x-left,y2-y))
                drawRect(shade,Offset(x2,y),Size(right-x2,y2-y))
            }
            if(!drawing)model.choices.forEachIndexed {i,item->
                val r=item.rect
                val x=f.x(r.left);val y=f.y(r.top)
                val w=f.x(r.right)-x;val h=f.y(r.bottom)-y
                if(selected!=r) {
                    drawRect(Color(0x8F09172F),Offset(x,y),Size(w,h),style=Stroke(3.dp.toPx()))
                    drawRect(if(selected==null)Color(0xFFFFDA80) else Color(0xA0FFE5AC),
                        Offset(x,y),Size(w,h),style=Stroke(1.5.dp.toPx()))
                }
                val radius=min(10.dp.toPx(),min(w,h)*.42f)
                if(radius>=5.dp.toPx() && selected!=r) {
                    val center=Offset(x+radius+1f,y+radius+1f)
                    drawCircle(Color(0xFF172B51),radius,center)
                    drawCircle(Color(0xFFFFDA80),radius,center,style=Stroke(1.dp.toPx()))
                    dotInk.textSize=radius*1.08f
                    drawContext.canvas.nativeCanvas.drawText((i+1).toString(),center.x,
                        center.y-(dotInk.ascent()+dotInk.descent())/2,dotInk)
                }
            }
            if(selected!=null) {
                val x=f.x(selected.left);val y=f.y(selected.top)
                val x2=f.x(selected.right);val y2=f.y(selected.bottom)
                val box=Size(x2-x,y2-y)
                drawRect(blue,Offset(x,y),box,style=Stroke(4.dp.toPx()))
                drawRect(Color.White,Offset(x,y),box,style=Stroke(1.5.dp.toPx()))
                val arm=min(17.dp.toPx(),min(box.width,box.height)*.30f)
                for(corner in 0..3) {
                    val l=corner%2==0
                    val u=corner<2
                    val point=Offset(if(l)x else x2,if(u)y else y2)
                    drawLine(Color.White,point,point+Offset(if(l)arm else -arm,0f),4.dp.toPx(),StrokeCap.Round)
                    drawLine(Color.White,point,point+Offset(0f,if(u)arm else -arm),4.dp.toPx(),StrokeCap.Round)
                }
            }
            if(drawing && freehand && trail.size>1) {
                path.reset()
                trail.forEachIndexed {i,point->if(i==0)path.moveTo(point.x,point.y) else path.lineTo(point.x,point.y)}
                drawPath(path,Color(0xCE18315C),style=Stroke(5.dp.toPx(),cap=StrokeCap.Round,join=StrokeJoin.Round))
                drawPath(path,Color(0xFFFFD582),style=Stroke(2.6.dp.toPx(),cap=StrokeCap.Round,join=StrokeJoin.Round))
            }
        }
    }
}
