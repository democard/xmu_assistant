package com.xmu.assistant

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CoursewarePage(
    courses: List<CourseSummary>,
    selectedCourse: CourseSummary?,
    coursewareItems: List<CoursewareUiItem>,
    selectedIds: Set<String>,
    onRefreshCourses: () -> Unit,
    onCourseSelected: (CourseSummary) -> Unit,
    onToggle: (String) -> Unit,
    onSelectAll: () -> Unit,
    onDownload: () -> Unit,
    onRefreshCourseware: () -> Unit,
    onOpenPlatform: () -> Unit,
    downloadProgress: String,
    downloadLoading: Boolean,
    coursesLoading: Boolean,
    coursesRefreshError: String,
    coursewareLoading: Boolean,
    coursewareRefreshError: String,
    loggedIn: Boolean,
    onCancelDownload: () -> Unit = {},
    onOpenItem: (CoursewareUiItem) -> Unit = {},
    onShareItem: (CoursewareUiItem) -> Unit = {},
) {
    var query by rememberSaveable { mutableStateOf("") }
    var selectedYear by rememberSaveable { mutableStateOf("全部") }
    var selectedSemester by rememberSaveable { mutableStateOf("全部") }
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    val listState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }

    val years = remember(courses) {
        listOf("全部") + courses.mapNotNull { courseYear(it.term) }.distinct().sortedDescending()
    }
    LaunchedEffect(years) {
        if (courses.isNotEmpty() && selectedYear !in years) selectedYear = "全部"
    }
    val semesters = listOf("全部", "第一学期", "第二学期", "第三学期")
    val filtered = remember(courses, query, selectedYear, selectedSemester) {
        filterCourses(courses, selectedYear, selectedSemester, query)
    }
    val counts = remember(coursewareItems) { coursewareCounts(coursewareItems) }
    val allSelected = coursewareItems.isNotEmpty() && coursewareItems.all { it.id in selectedIds }

    if (pickerOpen && courses.isNotEmpty()) {
        CoursewareCoursePickerSheet(
            courses = courses,
            filtered = filtered,
            selectedCourse = selectedCourse,
            query = query,
            onQueryChange = { query = it },
            years = years,
            selectedYear = selectedYear,
            onSelectYear = { selectedYear = it },
            semesters = semesters,
            selectedSemester = selectedSemester,
            onSelectSemester = { selectedSemester = it },
            onSelectCourse = { course ->
                onCourseSelected(course)
                pickerOpen = false
            },
            onDismiss = { pickerOpen = false },
        )
    }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        AppCard(
            onClick = if (courses.isNotEmpty()) {
                { pickerOpen = true }
            } else null,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconBox(R.drawable.ic_nav_folder, Modifier.size(36.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        selectedCourse?.title ?: "选择课程",
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        when {
                            selectedCourse != null -> selectedCourse.term.ifBlank { "点击切换其他课程" }
                            !loggedIn -> "登录后可读取课程列表"
                            courses.isNotEmpty() -> "共 ${courses.size} 门课程 · 点击挑选"
                            else -> "点击右侧刷新读取课程"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedButton(
                    onClick = { pickerOpen = true },
                    enabled = courses.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(10.dp),
                ) { Text(if (selectedCourse != null) "换课 ▾" else "选课 ▾", style = MaterialTheme.typography.labelMedium) }
                OutlinedButton(
                    onClick = onRefreshCourses,
                    enabled = !coursesLoading,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(10.dp),
                ) { Text(if (coursesLoading) "刷新中" else "刷新课程", style = MaterialTheme.typography.labelMedium) }
            }
            if (coursesLoading || coursesRefreshError.isNotBlank()) {
                RefreshStateBanner(coursesLoading, coursesRefreshError, courses.isNotEmpty())
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            if (selectedCourse == null) {
                item {
                    if (!loggedIn) {
                        EmptyState("请先登录", "登录后即可读取课程并下载课件。")
                    } else if (courses.isEmpty()) {
                        EmptyState("暂无课程", "点击上方刷新课程即可获取本学期课程列表。")
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            EmptyState("尚未选择课程", "共读取到 ${courses.size} 门课程，点击下方按钮选择一门即可浏览课件。")
                            Button(
                                onClick = { pickerOpen = true },
                                modifier = Modifier.fillMaxWidth().height(46.dp),
                            ) { Text("请选择课程") }
                        }
                    }
                }
            } else {
                item { SectionHeader("${selectedCourse.title} · 课件", "${coursewareItems.size} 条") }
                item {
                    AppCard {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            StatusBadge("已选 ${selectedIds.size} 项")
                            Text(
                                "可直接下载 ${counts.direct} · 入口 ${counts.entry} · 受限 ${counts.limited}",
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (downloadLoading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        if (downloadProgress.isNotBlank()) {
                            Text(downloadProgress, color = themePrimary(), fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
                        }
                        RefreshStateBanner(coursewareLoading, coursewareRefreshError, coursewareItems.isNotEmpty())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = onDownload,
                                enabled = selectedIds.isNotEmpty() && !downloadLoading,
                                modifier = Modifier.weight(1f),
                            ) { Text(if (downloadLoading) "下载中" else "下载（${selectedIds.size}）") }
                            if (downloadLoading) {
                                OutlinedButton(onClick = onCancelDownload) { Text("取消") }
                            } else {
                                OutlinedButton(onClick = onSelectAll, enabled = coursewareItems.isNotEmpty()) {
                                    Text(if (allSelected) "取消全选" else "全选")
                                }
                            }
                            OutlinedButton(onClick = onRefreshCourseware, enabled = !coursewareLoading) { Text("刷新课件") }
                        }
                    }
                }
                if (coursewareItems.isEmpty() && !coursewareLoading) {
                    item { EmptyState("暂无课件", "刷新后显示平台提供的课程资料。") }
                } else {
                    items(count = coursewareItems.size, key = { index -> "$index:${coursewareItems[index].id}" }) { index ->
                        val item = coursewareItems[index]
                        CoursewareItemCard(
                            item = item,
                            checked = item.id in selectedIds,
                            onToggle = { onToggle(item.id) },
                            onOpen = { onOpenItem(item) },
                            onShare = { onShareItem(item) },
                        )
                    }
                }
                item { OutlinedButton(onClick = onOpenPlatform, modifier = Modifier.fillMaxWidth()) { Text("打开平台页面") } }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CoursewareCoursePickerSheet(
    courses: List<CourseSummary>,
    filtered: List<CourseSummary>,
    selectedCourse: CourseSummary?,
    query: String,
    onQueryChange: (String) -> Unit,
    years: List<String>,
    selectedYear: String,
    onSelectYear: (String) -> Unit,
    semesters: List<String>,
    selectedSemester: String,
    onSelectSemester: (String) -> Unit,
    onSelectCourse: (CourseSummary) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("选择课程", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "显示 ${filtered.size} / 共 ${courses.size} 门 · 点击切换课件列表",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                label = { Text("搜索课程") },
                placeholder = { Text("课程名称或学期") },
                trailingIcon = if (query.isNotBlank()) {
                    { TextButton(onClick = { onQueryChange("") }) { Text("清除") } }
                } else null,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                singleLine = true,
            )
            if (years.size > 1) {
                FilterChipRow(label = "学年", options = years, selected = selectedYear, onSelected = onSelectYear)
            }
            FilterChipRow(label = "学期", options = semesters, selected = selectedSemester, onSelected = onSelectSemester)
            if (filtered.isEmpty()) {
                Text(
                    "没有匹配课程",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 18.dp),
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(count = filtered.size, key = { index -> "$index:${filtered[index].id}" }) { index ->
                        val course = filtered[index]
                        val isSelected = course.id == selectedCourse?.id
                        val accent = scheduleCourseColor(course.title)
                        Surface(
                            onClick = { onSelectCourse(course) },
                            color = if (isSelected) themePrimarySoft() else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(
                                if (isSelected) 1.5.dp else 1.dp,
                                if (isSelected) themePrimary() else MaterialTheme.colorScheme.outlineVariant,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier.width(4.dp).height(38.dp).background(accent, RoundedCornerShape(999.dp)),
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        course.title,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isSelected) themePrimary() else MaterialTheme.colorScheme.onSurface,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (course.term.isNotBlank()) {
                                        Text(
                                            course.term,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                if (isSelected) {
                                    StatusBadge("当前")
                                } else {
                                    Text("查看 ›", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = themePrimary())
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterChipRow(
    label: String,
    options: List<String>,
    selected: String,
    onSelected: (String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        options.forEach { option ->
            val active = option == selected
            Surface(
                onClick = { onSelected(option) },
                color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(9.dp),
            ) {
                Text(
                    option,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                )
            }
        }
    }
}
