package main

import (
	"fmt"
	"regexp"
	"strconv"
	"strings"
)

var bindingName = regexp.MustCompile(`^[A-Za-z_$][A-Za-z0-9_$]*$`)

func literal(v Value) string {
	if obj:=asObj(v); obj!=nil {
		var parts []string
		for _,k:=range obj.Keys() { key:=k; if !bindingName.MatchString(k) || k=="__proto__" {key="["+EncodeJSON(k,encCompact)+"]"}; parts=append(parts,key+":"+literal(objGet(obj,k))) }
		return "{"+strings.Join(parts,",")+"}"
	}
	return EncodeJSON(v,encCompact)
}

func shellArg(s string) string { return "'"+strings.ReplaceAll(s,"'",`'\''`)+"'" }

func sourceHint(a *Args,out *Printer,code string)(int,error) {
	return commandHint(a,out,"dsb -e "+shellArg(code))
}

func commandHint(a *Args,out *Printer,line string)(int,error) {
	for _,pair:=range []struct{key string; value *string}{{"--id",a.ID},{"--base-url",a.BaseURL},{"--use",a.Use},{"--host",a.Host},{"--session",a.Session},{"--out",a.Out},{"--select",a.Select},{"--record-dir",a.RecordDir}} {if pair.value!=nil {line+=" "+pair.key+" "+shellArg(*pair.value)}}
	if a.Port!=nil {line+=" --port "+strconv.Itoa(*a.Port)}
	if a.Timeout != 300 {line+=" --timeout "+strconv.FormatFloat(a.Timeout,'f',-1,64)}
	if a.Sensitive {line+=" --sensitive"}; if a.Raw {line+=" --raw"}; if a.Compact {line+=" --summary"}; if a.NoRecord {line+=" --no-record"}
	for _,f:=range a.Fields {line+=" --fields "+shellArg(f)}
	fmt.Fprintln(out.ErrOut,line); return ExitUsage,nil
}

func methodHint(a *Args,out *Printer,name string,p *Obj)(int,error){
	code:="await browserUse.run("+literal(name)+","+literal(p)+")"
	if bindingName.MatchString(name) {code="await browserUse."+name+"("+literal(p)+")"}
	if name=="go_to_url" && p.Len()==1 && p.Has("url") && a.Select==nil {code="await page.goto("+literal(objGet(p,"url"))+")"}
	if a.TextOnly {code="return ("+code+").data.text"}
	return sourceHint(a,out,code)
}

func migrationHint(a *Args,out *Printer)(int,error){
	p:=NewObj(); name:=a.Command
	put:=func(key string,v *string){if v!=nil {p.Set(key,*v)}}
	switch name {
	case "run": return translateRun(a,out)
	case "batch": return translateBatch(a,out)
	case "js":
		name="execute_js"; body,e:=readTextSource(*a.Script); if e!=nil{return ExitUsage,e};p.Set("body",body)
		vars,e:=parseKV(a.Var); if e!=nil{return ExitUsage,e}; if vars.Len()>0 {p.Set("vars",vars)}
	case "state":
		name="get_browser_state";if a.Highlight {p.Set("highlight",true)};if a.Screenshot {p.Set("screenshot",true)};if a.TextOnly {p.Set("includeElements",false)};if a.IncludeFrames {p.Set("includeFrames",true)}
		if a.ViewportExpansion!=nil {p.Set("viewportExpansion",numberFromInt(*a.ViewportExpansion))};if a.MaxElements!=nil {p.Set("maxElements",numberFromInt(*a.MaxElements))}
	case "methods","list_methods":
		code:="return browserUse.methods()"; if a.Filter!=nil {code+=".filter(x=>x.method.includes("+literal(*a.Filter)+"))"};return sourceHint(a,out,code)
	case "config":name="get_config"
	case "tasks":name="list_tasks"
	case "cancel":return commandHint(a,out,"dsb diagnose --cancel "+shellArg(*a.CommandID))
	case "job":name="get_job";put("jobId",a.JobID);p.Set("includeResult",true)
	case "profiles","profile":name="list_profiles";if action:=derefOr(a.Action,"list");action!="list" {name=action+"_profile";put("name",a.ProfileName);put("sourceUserDataDir",a.SourceUserDataDir);put("sourceProfileDirectory",a.SourceProfileDirectory)}
	case "recipes":name="list_recipes";if a.Run!=nil {name="run_recipe";put("name",a.Run);vars,e:=parseKV(a.Var);if e!=nil{return ExitUsage,e};p.Set("vars",vars)}
	case "attach","targets":
		if a.AdbSerial!=nil {
			line:="dsb start --adb "+shellArg(*a.AdbSerial)+" --package "+shellArg(*a.AndroidPackage)
			if name=="targets" {line+=" --list-targets"}
			if a.TargetURL!=nil {line+=" --url "+shellArg(*a.TargetURL)}
			if a.TargetID!=nil {line+=" --target-id "+shellArg(*a.TargetID)}
			return commandHint(a,out,line)
		}
		put("endpoint",a.Endpoint);put("url",a.TargetURL);put("targetId",a.TargetID)
	case "uploads":line:="dsb upload --list";if a.Delete!=nil{line="dsb upload --delete "+shellArg(*a.Delete)};return commandHint(a,out,line)
	case "selftest":return sourceHint(a,out,"await page.goto('data:text/html,<title>dsb</title>'); await expect(page).toHaveTitle('dsb')")
	}
	return methodHint(a,out,name,p)
}
