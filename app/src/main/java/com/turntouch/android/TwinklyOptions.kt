package com.turntouch.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.min
import kotlin.math.roundToInt

private val TwinklyMuted=Color(0xff808aa0)
private val TwinklyDivider=Color(0xffe0e5e8)

/** Both rows use the wider tap label, so their controls line up as on the Mac. */
@Composable private fun tapLabelWidth(vararg labels: String): Dp {
    val measurer=rememberTextMeasurer()
    val widest=labels.maxOf { measurer.measure(it,TextStyle(fontFamily=Effra,fontSize=13.sp)).size.width }
    return (with(LocalDensity.current) { widest.toDp() }+8.dp).coerceAtMost(120.dp)
}

/** "Checking...", "Not responding", "Off", or "On · <effect> · <brightness>%". */
fun twinklyStatus(light: TwinklyLight): String=when {
    !light.reachable -> if(light.checked)tr("Not responding") else tr("Checking...")
    !light.isOn -> tr("Off")
    else -> (listOf(tr("On"))+listOfNotNull(light.currentEffectName?.takeIf { it.isNotEmpty() },light.brightness.takeIf { it>=0 }?.let { "$it%" })).joinToString(" · ")
}

/** "Lights: N · On", "Lights: N · Off" or "Lights: N · Partly on". */
fun twinklyGroupStatus(members: List<TwinklyLight>): String {
    val count=tr("Lights: {0}", members.size)
    if(members.isEmpty()) return count
    val on=members.count { it.reachable && it.isOn }
    return count+" · "+when(on) { 0 -> tr("Off"); members.size -> tr("On"); else -> tr("Partly on") }
}

private fun twinklyGroupColor(members: List<TwinklyLight>)=when {
    members.any { it.reachable && it.isOn } -> Color(0xff34c759)
    members.isNotEmpty() && members.all { it.checked && !it.reachable } -> Color(0xffff3b30)
    else -> Color(0xffc5cad3)
}

private fun twinklyStatusColor(light: TwinklyLight)=when {
    !light.reachable -> if(light.checked)Color(0xffff3b30) else Color(0xffc5cad3)
    light.isOn -> Color(0xff34c759)
    else -> Color(0xffc5cad3)
}

/** Lists the saved lights with their status. Twinkly needs no pairing: search, then forget lights you don't want. */
@Composable fun TwinklyConnectionScreen(app: AppState,onDone: ()->Unit) {
    app.twinklyRevision
    val twinkly=app.twinkly
    val lights=twinkly.devices
    val groups=twinkly.groups
    // The group being edited; a blank id is a new group.
    var editing by remember { mutableStateOf<TwinklyGroup?>(null) }
    editing?.let { group -> TwinklyGroupEditor(twinkly,group.takeIf { it.id.isNotEmpty() }) { editing=null } }
    val searching=twinkly.state==Twinkly.State.Searching
    val lifecycleOwner=LocalLifecycleOwner.current
    LaunchedEffect(twinkly,lifecycleOwner) {
        if(twinkly.devices.isEmpty())twinkly.search() else twinkly.refreshDevices()
        // Keep each light's status current while this screen is showing.
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while(true) { delay(10_000); twinkly.refreshDevices(force=true,includeEffects=false) }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=24.dp),horizontalAlignment=Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            TextButton(onClick=onDone) { Text(tr("Back")) }
            Spacer(Modifier.weight(1f)); Text(app.catalog.mode("Twinkly").title,fontSize=20.sp); Spacer(Modifier.weight(1f))
            TextButton(onClick=onDone) { Text(tr("Done")) }
        }
        Column(Modifier.widthIn(max=540.dp).fillMaxWidth().padding(vertical=24.dp),horizontalAlignment=Alignment.CenterHorizontally) {
            Artwork("mode_twinkly",size=64.dp)
            Spacer(Modifier.height(24.dp))
            if(lights.isEmpty()) {
                if(searching) {
                    CircularProgressIndicator(Modifier.padding(bottom=20.dp))
                    Text(tr("Searching for Twinkly lights..."),fontSize=24.sp,fontFamily=Effra,fontWeight=FontWeight.Light,textAlign=TextAlign.Center)
                    Text(tr("Looking on your Wi-Fi network."),Modifier.padding(vertical=16.dp),color=TwinklyMuted,textAlign=TextAlign.Center)
                } else {
                    Text(twinkly.lastSearchMessage ?: tr("Find your Twinkly lights"),fontSize=28.sp,fontFamily=Effra,fontWeight=FontWeight.Light,textAlign=TextAlign.Center)
                    Text(tr("Make sure your Twinkly lights are plugged in and connected to the same Wi-Fi network as this Android device."),Modifier.padding(vertical=20.dp),textAlign=TextAlign.Center)
                    Button(onClick={ twinkly.search() }) { Text(tr("Search for Twinkly lights")) }
                }
            } else {
                if(groups.isNotEmpty()) {
                    TwinklySectionLabel(tr("Groups"))
                    TwinklyCard {
                        groups.forEachIndexed { index,group ->
                            if(index>0)HorizontalDivider(Modifier.padding(start=38.dp),thickness=0.5.dp,color=TwinklyDivider)
                            TwinklyGroupRow(group,twinkly.devicesIn(group),onEdit={ editing=group },onDelete={ twinkly.deleteGroup(group) })
                        }
                    }
                    TwinklySectionLabel(tr("Lights"))
                }
                TwinklyCard {
                    lights.forEachIndexed { index,light ->
                        if(index>0)HorizontalDivider(Modifier.padding(start=38.dp),thickness=0.5.dp,color=TwinklyDivider)
                        TwinklyLightRow(light) { twinkly.forget(light) }
                    }
                }
                Spacer(Modifier.height(20.dp))
                if(searching) Row(verticalAlignment=Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
                    Text(tr("Searching for Twinkly lights..."),Modifier.padding(start=10.dp),fontSize=14.sp,color=TwinklyMuted)
                } else Column(horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick={ twinkly.search() }) { Text(tr("Search for new lights")) }
                    OutlinedButton(onClick={ editing=TwinklyGroup("","",emptyList()) }) { Text(tr("New group...")) }
                }
            }
        }
    }
}

@Composable private fun TwinklySectionLabel(text: String) {
    Text(text,Modifier.fillMaxWidth().padding(start=16.dp,top=4.dp,bottom=8.dp),fontFamily=Effra,fontSize=13.sp,color=TwinklyMuted)
}

@Composable private fun TwinklyCard(content: @Composable ColumnScope.()->Unit) {
    Column(Modifier.fillMaxWidth().padding(bottom=16.dp).clip(RoundedCornerShape(14.dp)).border(0.5.dp,Color(0xffd3d7d9),RoundedCornerShape(14.dp)).background(Color.White),content=content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun TwinklyGroupRow(group: TwinklyGroup,members: List<TwinklyLight>,onEdit: ()->Unit,onDelete: ()->Unit) {
    val name=group.name.ifEmpty { tr("Group") }
    Row(Modifier.fillMaxWidth().heightIn(min=60.dp).padding(start=16.dp,end=4.dp,top=8.dp,bottom=8.dp),verticalAlignment=Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(twinklyGroupColor(members)))
        Column(Modifier.weight(1f).padding(horizontal=12.dp)) {
            Text(name,fontSize=17.sp,color=Ink,maxLines=1,overflow=TextOverflow.Ellipsis)
            Text(twinklyGroupStatus(members),Modifier.padding(top=2.dp),fontSize=13.sp,color=TwinklyMuted,maxLines=1,overflow=TextOverflow.Ellipsis)
        }
        if(group.custom) {
            TextButton(onClick=onEdit,Modifier.semantics { contentDescription=tr("Edit {0}", name) }) { Text(tr("Edit"),fontSize=14.sp,color=TwinklyMuted) }
            TextButton(onClick=onDelete,Modifier.semantics { contentDescription=tr("Delete {0}", name) }) { Text(tr("Delete"),fontSize=14.sp,color=TwinklyMuted) }
        } else {
            // Long press explains why a Twinkly group can only be renamed.
            TooltipBox(TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),{ PlainTooltip { Text(tr("These lights are synced as a group in the Twinkly app.")) } },rememberTooltipState()) {
                TextButton(onClick=onEdit,Modifier.semantics { contentDescription=tr("Rename {0}", name) }) { Text(tr("Rename"),fontSize=14.sp,color=TwinklyMuted) }
            }
        }
    }
}

/** Creates or edits a Turn Touch group, or renames a Twinkly group (whose lights the Twinkly app manages). */
@Composable private fun TwinklyGroupEditor(twinkly: Twinkly,group: TwinklyGroup?,onDismiss: ()->Unit) {
    val custom=group==null || group.custom
    var name by remember { mutableStateOf(group?.name.orEmpty()) }
    var chosen by remember { mutableStateOf(group?.lights.orEmpty().toSet()) }
    val lights=twinkly.devices
    AlertDialog(onDismissRequest=onDismiss,
        title={ Text(if(group==null)tr("New group") else if(custom)tr("Edit group") else tr("Rename group")) },
        text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(if(custom)tr("Name the group and choose its lights.") else tr("These lights are synced as a group in the Twinkly app, which manages its lights."),fontSize=14.sp)
                OutlinedTextField(name,{ name=it },Modifier.fillMaxWidth().padding(vertical=12.dp),placeholder={ Text(tr("Group name")) },singleLine=true)
                if(custom)lights.forEach { light ->
                    val checked=light.id in chosen
                    Row(Modifier.fillMaxWidth().heightIn(min=44.dp).clickable { chosen=if(checked)chosen-light.id else chosen+light.id },verticalAlignment=Alignment.CenterVertically) {
                        Checkbox(checked,null)
                        Text(light.name,Modifier.padding(start=8.dp),fontFamily=Effra,fontSize=15.sp,color=Ink,maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                }
            }
        },
        // A Turn Touch group needs at least one light.
        confirmButton={ TextButton(onClick={ twinkly.saveGroup(name,lights.map { it.id }.filter { it in chosen },group?.id); onDismiss() },enabled=!custom || lights.any { it.id in chosen }) { Text(tr("Save")) } },
        dismissButton={ TextButton(onClick=onDismiss) { Text(tr("Cancel")) } })
}

@Composable private fun TwinklyLightRow(light: TwinklyLight,onForget: ()->Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min=60.dp).padding(start=16.dp,end=4.dp,top=8.dp,bottom=8.dp),verticalAlignment=Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(twinklyStatusColor(light)))
        Column(Modifier.weight(1f).padding(horizontal=12.dp)) {
            Text(light.name,fontSize=17.sp,color=Ink,maxLines=1,overflow=TextOverflow.Ellipsis)
            Text(twinklyStatus(light),Modifier.padding(top=2.dp),fontSize=13.sp,color=TwinklyMuted,maxLines=1,overflow=TextOverflow.Ellipsis)
        }
        TextButton(onClick=onForget,Modifier.semantics { contentDescription=tr("Forget {0}", light.name) }) { Text(tr("Forget"),fontSize=14.sp,color=TwinklyMuted) }
    }
}

/** Per-button options: which lights, which effects, and how long Sleep fades. Every change saves immediately. */
@Composable fun TwinklyBindingOptions(app: AppState,binding: Binding,pairedDouble: Boolean,onChange: (Binding)->Unit) {
    app.twinklyRevision
    val twinkly=app.twinkly
    val lights=twinkly.devices
    Column(Modifier.fillMaxWidth().semantics { contentDescription=tr("{0} button options", "Twinkly") }) {
        if(lights.isEmpty()) {
            Text(tr("Find your Twinkly lights"),Modifier.padding(top=8.dp),fontFamily=Effra,fontSize=15.sp,color=Ink)
            Text(tr("Make sure your Twinkly lights are plugged in and connected to the same Wi-Fi network as this Android device."),Modifier.padding(top=4.dp),fontSize=13.sp,color=TwinklyMuted)
            TextButton(onClick={ app.screen="connect:Twinkly" }) { Text(tr("Search for Twinkly lights")) }
        } else {
            val selected=twinkly.devicesFor(binding.options[Twinkly.DEVICES])
            when(binding.action) {
                "TTModeTwinklyEffect" -> TwinklyEffectOptions(twinkly,binding,selected,pairedDouble,onChange)
                "TTModeTwinklySleep" -> TwinklySleepOptions(binding,pairedDouble,onChange)
            }
            val groups=twinkly.groups
            if(lights.size>=2 || groups.isNotEmpty())TwinklyLightChoices(twinkly,lights,groups,binding,onChange)
        }
    }
}

@Composable private fun TwinklyEffectOptions(twinkly: Twinkly,binding: Binding,selected: List<TwinklyLight>,pairedDouble: Boolean,onChange: (Binding)->Unit) {
    val effects=twinkly.effectsFor(selected)
    var refreshing by remember { mutableStateOf(false) }
    val scope=rememberCoroutineScope()
    val current by rememberUpdatedState(binding)
    LaunchedEffect(effects.map { it.id },pairedDouble) {
        // Unchosen effects default to the first and second, so the button shows what it plays.
        if(effects.isEmpty())return@LaunchedEffect
        var options=current.options
        if(options[Twinkly.EFFECT].isNullOrBlank())options=options+(Twinkly.EFFECT to effects[0].id)+(Twinkly.EFFECT_TITLE to effects[0].name)
        if(pairedDouble && options[Twinkly.DOUBLE_EFFECT].isNullOrBlank()) {
            val effect=effects[min(1,effects.size-1)]
            options=options+(Twinkly.DOUBLE_EFFECT to effect.id)+(Twinkly.DOUBLE_EFFECT_TITLE to effect.name)
        }
        if(options!=current.options)onChange(current.copy(options=options))
    }
    fun choices(key: String,titleKey: String): List<DeviceChoice> {
        val list=effects.map { DeviceChoice(it.id,it.name) }
        val saved=binding.options[key]?.takeIf { it.isNotBlank() } ?: return list
        // Keep showing a saved choice that the selected lights no longer list.
        return if(list.any { it.id==saved })list else listOf(DeviceChoice(saved,TwinklyEffect(saved,binding.options[titleKey].orEmpty()).displayName))+list
    }
    fun save(key: String,titleKey: String,id: String) {
        val name=effects.firstOrNull { it.id==id }?.name ?: binding.options[titleKey].orEmpty()
        onChange(binding.copy(options=binding.options+(key to id)+(titleKey to name)))
    }
    val refresh: ()->Unit={
        if(!refreshing)scope.launch { refreshing=true; try { twinkly.refreshEffects(selected) } finally { refreshing=false } }
    }
    val placeholder=if(effects.isEmpty())tr("No effects found") else tr("Choose effect")
    val labelWidth=if(pairedDouble)tapLabelWidth(tr("Single tap"),tr("Double tap")) else null
    InlineChoice(if(pairedDouble)"Single tap" else "Effect",choices(Twinkly.EFFECT,Twinkly.EFFECT_TITLE),binding.options[Twinkly.EFFECT],loading=refreshing,
        onRefresh=refresh,placeholder=placeholder,emptyText=tr("No effects found"),labelWidth=labelWidth) { save(Twinkly.EFFECT,Twinkly.EFFECT_TITLE,it) }
    if(pairedDouble)InlineChoice("Double tap",choices(Twinkly.DOUBLE_EFFECT,Twinkly.DOUBLE_EFFECT_TITLE),binding.options[Twinkly.DOUBLE_EFFECT],
        placeholder=placeholder,emptyText=tr("No effects found"),alignWithRefresh=true,labelWidth=labelWidth) { save(Twinkly.DOUBLE_EFFECT,Twinkly.DOUBLE_EFFECT_TITLE,it) }
    Text(if(effects.isEmpty())tr("No effects found yet. Make sure your lights are on the network, then refresh.") else tr("Effects saved on your lights in the Twinkly app appear here."),
        Modifier.padding(vertical=4.dp),fontSize=12.sp,color=TwinklyMuted)
}

@Composable private fun TwinklySleepOptions(binding: Binding,pairedDouble: Boolean,onChange: (Binding)->Unit) {
    val single=if(pairedDouble)tr("Single tap") else tr("Duration")
    val labelWidth=if(pairedDouble)tapLabelWidth(single,tr("Double tap")) else tapLabelWidth(single)
    TwinklyDurationRow(single,labelWidth,Twinkly.DURATION,30,binding,onChange)
    if(pairedDouble)TwinklyDurationRow(tr("Double tap"),labelWidth,Twinkly.DOUBLE_DURATION,2,binding,onChange)
}

@Composable private fun TwinklyDurationRow(label: String,labelWidth: Dp,key: String,fallback: Int,binding: Binding,onChange: (Binding)->Unit) {
    val saved=(binding.options[key]?.toIntOrNull() ?: fallback).coerceIn(0,120)
    var value by remember(key,saved) { mutableFloatStateOf(saved.toFloat()) }
    val current by rememberUpdatedState(binding)
    Row(Modifier.fillMaxWidth().padding(vertical=2.dp),verticalAlignment=Alignment.CenterVertically) {
        Text(label,Modifier.width(labelWidth),fontFamily=Effra,fontSize=13.sp,color=Ink)
        Slider(value,{ value=it.roundToInt().toFloat() },Modifier.weight(1f).padding(horizontal=8.dp).semantics { contentDescription=tr("{0}: sleep duration", label) },
            valueRange=0f..120f,colors=SliderDefaults.colors(thumbColor=Blue,activeTrackColor=Blue,inactiveTrackColor=Color(0xffd5dbe2),activeTickColor=Color.White,inactiveTickColor=Blue),
            onValueChangeFinished={
                val seconds=value.roundToInt()
                if(seconds!=saved)onChange(current.copy(options=current.options+(key to seconds.toString())))
            })
        Text(Twinkly.durationText(value.roundToInt()),Modifier.width(88.dp),fontFamily=Effra,fontSize=13.sp,color=TwinklyMuted)
    }
}

/** Groups, then lights. A light in a selected group shows as included and can't be unticked on its own. */
@Composable private fun TwinklyLightChoices(twinkly: Twinkly,lights: List<TwinklyLight>,groups: List<TwinklyGroup>,binding: Binding,onChange: (Binding)->Unit) {
    val value=binding.options[Twinkly.DEVICES]
    val selection=twinkly.savedSelection(value)
    fun toggle(id: String,on: Boolean) {
        val next=twinkly.toggleSelection(value,id,on)
        if(next==value)return // A button always controls at least one light.
        onChange(binding.copy(options=if(next==null)binding.options-Twinkly.DEVICES else binding.options+(Twinkly.DEVICES to next)))
    }
    val viaGroups=groups.filter { selection?.contains(it.id)==true }.flatMap { it.lights }.toSet()
    if(groups.isNotEmpty()) {
        Text(tr("Groups"),Modifier.padding(top=12.dp,bottom=2.dp),fontFamily=Effra,fontSize=13.sp,color=Ink)
        groups.forEach { group ->
            val checked=selection?.contains(group.id)==true
            TwinklyCheckRow(group.name.ifEmpty { tr("Group") },checked) { toggle(group.id,!checked) }
        }
    }
    Text(tr("Lights"),Modifier.padding(top=12.dp,bottom=2.dp),fontFamily=Effra,fontSize=13.sp,color=Ink)
    lights.forEach { light ->
        val inGroup=light.id in viaGroups && selection?.contains(light.id)!=true
        val checked=selection==null || selection.contains(light.id) || inGroup
        TwinklyCheckRow(light.name,checked,enabled=!inGroup,detail=if(inGroup)tr("Included in a selected group.") else null) { toggle(light.id,!checked) }
    }
}

@Composable private fun TwinklyCheckRow(title: String,checked: Boolean,enabled: Boolean=true,detail: String?=null,onToggle: ()->Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min=44.dp).clickable(enabled=enabled,onClick=onToggle),verticalAlignment=Alignment.CenterVertically) {
        Checkbox(checked,null,enabled=enabled)
        Column(Modifier.padding(start=8.dp)) {
            Text(title,fontFamily=Effra,fontSize=15.sp,color=if(enabled)Ink else TwinklyMuted,maxLines=1,overflow=TextOverflow.Ellipsis)
            detail?.let { Text(it,fontSize=12.sp,color=TwinklyMuted) }
        }
    }
}
