package dev.n2k02.adb.core

import java.io.ByteArrayInputStream
import java.lang.management.ManagementFactory
import kotlin.random.Random
import org.junit.Test
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue

private data class Sample(val wall:Long,val cpu:Long,val alloc:Long)
private val begin="__adbcore_bench-BEGIN"
private val end="__adbcore_bench-END"
class NativeDelimiterBenchmarkTest {
    @Test fun currentKotlinVsNativeSameInput() {
    if (System.getProperty("adb.frame.native.required") == "true") assertTrue(NativeDelimiterScan.available) else assumeTrue(NativeDelimiterScan.available)
    val thread=ManagementFactory.getThreadMXBean()
    if(thread.isCurrentThreadCpuTimeSupported) thread.isThreadCpuTimeEnabled=true
    val heap=(thread as? com.sun.management.ThreadMXBean)?.takeIf{it.isThreadAllocatedMemorySupported}
    if(heap != null && !heap.isThreadAllocatedMemoryEnabled) heap.isThreadAllocatedMemoryEnabled=true
    val id=Thread.currentThread().id
    fun time(block:()->String): Pair<String,Sample> {
        val a=heap?.getThreadAllocatedBytes(id)?:-1
        val c=thread.currentThreadCpuTime
        val t=System.nanoTime()
        val v=block()
        val wall=System.nanoTime()-t
        val cpu=thread.currentThreadCpuTime-c
        val allocated=heap?.getThreadAllocatedBytes(id)?.minus(a)?:-1
        return v to Sample(wall,cpu,allocated)
    }
    fun median(values:List<Sample>,metric:(Sample)->Long)=values.map(metric).sorted()[values.size/2]
    val fixtures= linkedMapOf<String,String>(
        "uid" to "2000",
        "rows50" to (0 until 50).joinToString("\n") { i -> "1720012345.123 1000 42 43 I Synthetic: entry $i "+if(i%13==0)"café 😀" else "sample "+"a".repeat(50) },
        "rows500" to (0 until 500).joinToString("\n") { i -> "1720012345.123 1000 42 43 I Synthetic: entry $i "+if(i%13==0)"café 😀" else "sample "+"a".repeat(50) },
        "rows2000" to (0 until 2000).joinToString("\n") { i -> "1720012345.123 1000 42 43 I Synthetic: entry $i "+if(i%13==0)"café 😀" else "sample "+"a".repeat(50) },
        "longLine" to "a".repeat(256*1024),
        "dense" to ("a\n".repeat(65_000)+"z")
    )
    repeat(2) { run ->
        for ((name,body) in fixtures) {
            val repetitions=96
            val bytes=("echo\r\n$begin\n$body\n$end\n").repeat(repetitions).toByteArray(Charsets.UTF_8)
            val old=ShellResponseReader(ByteArrayInputStream(bytes).reader(Charsets.UTF_8),useNativeScanner=false)
            val candidate=ShellResponseReader(ByteArrayInputStream(bytes).reader(Charsets.UTF_8))
            val a=ArrayList<Sample>(); val b=ArrayList<Sample>()
            val random=Random(331+run)
            repeat(repetitions){ i ->
                val first:Pair<String,Sample>; val second:Pair<String,Sample>
                if(random.nextBoolean()){
                    first=time{old.response(begin,end)}
                    second=time{candidate.response(begin,end)}
                }else{
                    second=time{candidate.response(begin,end)}
                    first=time{old.response(begin,end)}
                }
                check(first.first==body && second.first==body)
                if(i>=32){a+=first.second;b+=second.second}
            }
            if(body.length >= 1024) check(candidate.nativeScanCountForTesting() > 0)
            println("ADB native same-input benchmark run=$run case=$name chars=${body.length} kotlinWallUs=${median(a,Sample::wall)/1000} rustWallUs=${median(b,Sample::wall)/1000} kotlinCpuUs=${median(a,Sample::cpu)/1000} rustCpuUs=${median(b,Sample::cpu)/1000} kotlinJvmAllocated=${median(a,Sample::alloc)} rustJvmAllocated=${median(b,Sample::alloc)}")
        }
    }
}

}
